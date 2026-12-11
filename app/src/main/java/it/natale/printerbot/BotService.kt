package it.natale.printerbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Servizio in primo piano: resta attivo a schermo spento (wake lock + wifi lock),
 * legge i messaggi del gruppo via long polling e li stampa in ordine.
 */
class BotService : Service() {

    companion object {
        const val ACTION_STOP = "it.natale.printerbot.STOP"
        const val ACTION_TEST = "it.natale.printerbot.TEST"
        private const val CHANNEL = "printerbot"
        private const val NOTIF_ID = 1

        @Volatile var instance: BotService? = null; private set

        fun start(ctx: Context) {
            val i = Intent(ctx, BotService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, BotService::class.java).setAction(ACTION_STOP))
        }
    }

    lateinit var prefs: Prefs; private set
    private lateinit var queue: JobQueue
    private lateinit var printer: BlePrinter
    private lateinit var renderer: Renderer
    private var tg: Telegram? = null
    private var botUsername = ""

    @Volatile private var running = false
    private var pollThread: Thread? = null
    private var printThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile var telegramOk = false; private set
    @Volatile var lastError: String = ""; private set
    @Volatile var currentJob: String = ""; private set
    private val startedAt = System.currentTimeMillis()
    private val adminCache = ConcurrentHashMap<Long, Pair<Boolean, Long>>()
    private val lastByUser = ConcurrentHashMap<Long, Long>()
    @Volatile private var problemAlerted: String? = null
    @Volatile private var disconnectedSince = 0L
    @Volatile private var disconnectAlerted = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        queue = JobQueue(filesDir)
        renderer = Renderer(prefs)
        printer = BlePrinter(this, prefs)
        printer.onStatus = { st -> onPrinterStatus(st) }
        printer.onDisconnected = { AppLog.w("Stampante disconnessa"); refreshNotification(); queue.wake() }
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { shutdown(); return START_NOT_STICKY }
            ACTION_TEST -> enqueueTest()
        }
        if (!running) {
            val n = buildNotification()
            if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            else startForeground(NOTIF_ID, n)
            running = true
            instance = this
            acquireLocks()
            pollThread = Thread({ pollLoop() }, "tg-poll").apply { start() }
            printThread = Thread({ printLoop() }, "printer").apply { start() }
            AppLog.i("Servizio avviato")
        }
        return START_STICKY
    }

    private fun shutdown() {
        AppLog.i("Servizio fermato")
        running = false
        instance = null
        pollThread?.interrupt()
        printThread?.interrupt()
        queue.wake()
        Thread { printer.disconnect() }.start()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ locks / notifica

    private fun acquireLocks() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PrinterBot::service").apply {
            setReferenceCounted(false); acquire()
        }
        val wm = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        @Suppress("DEPRECATION")
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PrinterBot::wifi").apply {
            setReferenceCounted(false); acquire()
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.release() }
        runCatching { wifiLock?.release() }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "Bot stampante", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, BotService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL) else @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("Stampante Natale")
            .setContentText(shortStatus())
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Ferma", stop).build())
            .build()
    }

    fun refreshNotification() {
        if (!running) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }

    private fun shortStatus(): String {
        val p = if (printer.connected) "stampante OK" else "stampante NON connessa"
        val t = if (telegramOk) "Telegram OK" else "Telegram ?"
        val pause = if (prefs.paused) " · IN PAUSA" else ""
        return "$p · $t · coda ${queue.size()} · stampati ${prefs.printedCount}$pause"
    }

    fun statusText(): String {
        val st = printer.lastStatus
        val up = (System.currentTimeMillis() - startedAt) / 60000
        return buildString {
            appendLine("🖨 Stampante: " + if (printer.connected) "connessa (${printer.deviceName}, ${printer.proto})" else "NON connessa")
            if (st != null) {
                append("   Stato: " + if (st.ok) "pronta" else "⚠️ ${st.problem}")
                st.battery?.let { append(" · batteria $it%") }
                st.temperature?.let { append(" · temp $it°") }
                appendLine()
            }
            appendLine("⏯ " + if (prefs.paused) "IN PAUSA" else "Attiva")
            appendLine("📥 In coda: ${queue.size()}" + if (currentJob.isNotEmpty()) " (in stampa: $currentJob)" else "")
            appendLine("✅ Stampati: ${prefs.printedCount}")
            appendLine("⚙️ Densità ${prefs.density} · foto ${onOff(prefs.printPhotos)} · testi ${onOff(prefs.printTexts)}")
            appendLine("📡 Telegram: " + if (telegramOk) "OK" else "problemi di rete")
            append("⏱ Attivo da $up min")
            if (lastError.isNotEmpty()) append("\n❗ Ultimo errore: $lastError")
        }
    }

    private fun onOff(b: Boolean) = if (b) "on" else "off"

    // ------------------------------------------------------------------ Telegram

    private fun pollLoop() {
        var backoff = 2000L
        while (running) {
            try {
                val token = prefs.botToken
                if (token.isEmpty()) { telegramOk = false; Thread.sleep(3000); continue }
                val api = tg ?: Telegram(token).also { t ->
                    val me = t.getMe()
                    botUsername = me.optString("username")
                    AppLog.i("Bot collegato: @$botUsername")
                    t.setCommands()
                    tg = t
                }
                val updates = api.getUpdates(prefs.updateOffset + 0, 50)
                if (!telegramOk) { telegramOk = true; refreshNotification() }
                backoff = 2000L
                for (i in 0 until updates.length()) {
                    val u = updates.getJSONObject(i)
                    val id = u.getLong("update_id")
                    u.optJSONObject("message")?.let { m ->
                        try { handleMessage(api, m) } catch (e: Exception) { AppLog.e("Errore gestione messaggio", e) }
                    }
                    prefs.updateOffset = id + 1
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Telegram.ApiException) {
                telegramOk = false
                lastError = "Telegram: ${e.message}"
                AppLog.e("Telegram API: ${e.message}")
                if (e.code == 401 || e.code == 404) tg = null // token errato
                if (e.code == 409) AppLog.e("Un'altra istanza del bot sta leggendo gli aggiornamenti (webhook o altro telefono)")
                sleepQuiet(backoff); backoff = (backoff * 2).coerceAtMost(30000)
            } catch (e: Exception) {
                if (telegramOk) { telegramOk = false; refreshNotification() }
                AppLog.w("Rete: ${e.message}")
                sleepQuiet(backoff); backoff = (backoff * 2).coerceAtMost(30000)
            }
        }
    }

    private fun sleepQuiet(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }

    fun reconnectTelegram() { tg = null }

    private fun displayName(from: JSONObject?): String {
        if (from == null) return "?"
        val n = listOf(from.optString("first_name"), from.optString("last_name")).filter { it.isNotBlank() }.joinToString(" ")
        return n.ifBlank { from.optString("username", "?") }
    }

    private fun handleMessage(api: Telegram, m: JSONObject) {
        val chat = m.getJSONObject("chat")
        val chatId = chat.getLong("id")
        val chatType = chat.optString("type")
        val from = m.optJSONObject("from")
        val userId = from?.optLong("id") ?: 0L
        if (from?.optBoolean("is_bot") == true) return
        val msgId = m.getLong("message_id")
        val text = m.optString("text").takeIf { m.has("text") }
        val caption = m.optString("caption").takeIf { m.has("caption") }
        val content = text ?: caption

        if (content != null && content.startsWith("/")) {
            val first = content.substringBefore(' ').substringBefore('\n')
            val target = first.substringAfter('@', "")
            if (target.isEmpty() || target.equals(botUsername, true)) {
                val cmd = first.substring(1).substringBefore('@').lowercase()
                val args = content.substringAfter(' ', "").trim()
                handleCommand(api, chatId, chatType, chat.optString("title"), userId, msgId, cmd, args)
            }
            return
        }

        if (chatId != prefs.chatId) {
            if (chatType == "private") {
                api.sendMessage(chatId, "Ciao! Sono il bot della stampante. Il tuo ID utente è $userId.\nScrivi nel gruppo collegato per stampare.")
            } else if (prefs.chatId == 0L) {
                AppLog.w("Messaggio dal gruppo \"${chat.optString("title")}\" ($chatId) ignorato: scrivi /collega nel gruppo")
            }
            return
        }

        // --- contenuto da stampare
        var photoId: String? = null
        var body = content
        m.optJSONArray("photo")?.let { arr ->
            // la piu' piccola con larghezza >= 2x testina, altrimenti la piu' grande
            var best: JSONObject? = null
            for (i in 0 until arr.length()) {
                val p = arr.getJSONObject(i)
                if (best == null || (best.getInt("width") < prefs.widthDots * 2 && p.getInt("width") > best.getInt("width"))) best = p
            }
            photoId = best?.getString("file_id")
        }
        m.optJSONObject("document")?.let { d ->
            if (d.optString("mime_type").startsWith("image/") && d.optLong("file_size") < 20_000_000) photoId = d.getString("file_id")
        }
        m.optJSONObject("sticker")?.let { s ->
            if (!s.optBoolean("is_animated") && !s.optBoolean("is_video")) photoId = s.getString("file_id")
            else {
                photoId = s.optJSONObject("thumbnail")?.optString("file_id")
                if (photoId == null) body = s.optString("emoji", "[sticker]")
            }
        }
        if (photoId == null) {
            (m.optJSONObject("video") ?: m.optJSONObject("animation") ?: m.optJSONObject("video_note"))?.let { v ->
                photoId = v.optJSONObject("thumbnail")?.optString("file_id")
            }
        }
        if (m.has("poll")) body = "📊 " + m.getJSONObject("poll").optString("question")
        if (m.has("location") && body == null) body = "📍 posizione"
        if (m.has("contact") && body == null) body = "👤 " + m.getJSONObject("contact").optString("first_name")

        if (photoId != null && !prefs.printPhotos) photoId = null
        if (photoId == null && !prefs.printTexts) return
        if (photoId == null && body.isNullOrBlank()) return // vocali, messaggi di servizio, ecc.

        val cd = prefs.userCooldownSec
        if (cd > 0) {
            val last = lastByUser[userId] ?: 0L
            if (System.currentTimeMillis() - last < cd * 1000L) {
                api.sendMessage(chatId, "⏳ Calma ${displayName(from)}, aspetta qualche secondo tra un messaggio e l'altro!", msgId, silent = true)
                return
            }
            lastByUser[userId] = System.currentTimeMillis()
        }

        val time = SimpleDateFormat("HH:mm", Locale.ITALY).format(Date(m.optLong("date", System.currentTimeMillis() / 1000) * 1000))
        val job = queue.add { id -> PrintJob(id, chatId, msgId, displayName(from), time, body, photoId) }
        AppLog.i("In coda #${job.id} da ${job.author}" + (if (photoId != null) " [foto]" else "") + " (coda ${queue.size()})")
        refreshNotification()
    }

    private fun isAdmin(api: Telegram, userId: Long): Boolean {
        if (userId in prefs.adminIdSet()) return true
        val group = prefs.chatId
        if (group == 0L) return false
        val cached = adminCache[userId]
        if (cached != null && System.currentTimeMillis() - cached.second < 5 * 60_000) return cached.first
        val ok = runCatching { api.getChatMemberStatus(group, userId) in setOf("creator", "administrator") }.getOrDefault(false)
        adminCache[userId] = ok to System.currentTimeMillis()
        return ok
    }

    private fun handleCommand(api: Telegram, chatId: Long, chatType: String, chatTitle: String, userId: Long, msgId: Long, cmd: String, args: String) {
        val inGroup = chatType == "group" || chatType == "supergroup"
        fun reply(t: String) = api.sendMessage(chatId, t, msgId, silent = true)
        AppLog.i("Comando /$cmd $args da $userId in $chatId")

        when (cmd) {
            "start", "aiuto", "help" -> { reply(helpText()); return }
            "id" -> { reply("Chat: $chatId\nUtente: $userId"); return }
            "stato", "status" -> { printer.requestStatus(); Thread.sleep(400); reply(statusText()); return }
            "collega" -> {
                if (!inGroup) { reply("Usa /collega dentro al gruppo da stampare."); return }
                // il primo collegamento e' libero; per cambiare gruppo serve un admin
                if (prefs.chatId != 0L && prefs.chatId != chatId && userId !in prefs.adminIdSet()) {
                    reply("Sono già collegato a un altro gruppo. Serve un ID admin configurato nell'app per cambiarlo."); return
                }
                prefs.chatId = chatId
                prefs.chatTitle = chatTitle
                adminCache.clear()
                AppLog.i("Collegato al gruppo \"$chatTitle\" ($chatId)")
                reply("🎄 Collegato! Da ora stampo tutti i messaggi e le foto di \"$chatTitle\".\n" +
                      "Ricorda: in @BotFather → /setprivacy → Disable, altrimenti non vedo i messaggi normali.")
                return
            }
        }

        if (!isAdmin(api, userId)) {
            if (inGroup) reply("Solo gli amministratori del gruppo possono usare /$cmd.")
            else reply("Non sei autorizzato. Il tuo ID è $userId: aggiungilo agli admin nell'app.")
            return
        }

        when (cmd) {
            "pausa", "pause" -> { prefs.paused = true; reply("⏸ Stampa in pausa. I messaggi restano in coda (${queue.size()})."); refreshNotification() }
            "riprendi", "resume", "play" -> { prefs.paused = false; queue.wake(); reply("▶️ Stampa ripresa. In coda: ${queue.size()}."); refreshNotification() }
            "restart", "riavvia" -> {
                prefs.paused = false
                problemAlerted = null
                Thread { printer.disconnect(); queue.wake() }.start()
                reconnectTelegram()
                reply("🔄 Riconnetto la stampante...")
            }
            "coda", "queue" -> reply("📥 In coda: ${queue.size()}")
            "svuota", "clear" -> { val n = queue.clear(); reply("🗑 Eliminati $n messaggi dalla coda."); refreshNotification() }
            "test" -> { enqueueTest(); reply("🧪 Pagina di prova in coda.") }
            "densita", "densità", "density" -> {
                val d = args.toIntOrNull()
                if (d == null || d !in 1..3) reply("Uso: /densita 1 (chiara), 2 (media), 3 (scura). Attuale: ${prefs.density}")
                else { prefs.density = d; reply("Densità impostata a $d.") }
            }
            "foto" -> { toggle(args, prefs.printPhotos) { prefs.printPhotos = it }; reply("📷 Stampa foto: ${onOff(prefs.printPhotos)}") }
            "testo", "testi" -> { toggle(args, prefs.printTexts) { prefs.printTexts = it }; reply("💬 Stampa testi: ${onOff(prefs.printTexts)}") }
            "stampa" -> {
                if (args.isBlank()) reply("Uso: /stampa testo da stampare")
                else queue.add { id -> PrintJob(id, chatId, msgId, "📢", SimpleDateFormat("HH:mm", Locale.ITALY).format(Date()), args, null) }
            }
            else -> reply("Comando sconosciuto. /aiuto per l'elenco.")
        }
    }

    private fun toggle(args: String, current: Boolean, set: (Boolean) -> Unit) {
        when (args.lowercase()) {
            "on", "si", "sì", "1" -> set(true)
            "off", "no", "0" -> set(false)
            else -> set(!current)
        }
    }

    private fun helpText() = """
        🎄 Bot stampante di Natale
        Ogni messaggio e ogni foto inviati al gruppo vengono stampati!

        Comandi per tutti:
        /stato – stato di stampante e coda
        /aiuto – questo messaggio

        Comandi per gli admin:
        /pausa – sospende la stampa (la coda resta)
        /riprendi – riprende la stampa
        /restart – riconnette la stampante
        /coda – messaggi in attesa
        /svuota – cancella la coda
        /test – pagina di prova
        /densita 1|2|3 – intensità di stampa
        /foto on|off – stampa delle foto
        /testo on|off – stampa dei testi
        /stampa <testo> – stampa un avviso
        /collega – collega il gruppo alla stampante
    """.trimIndent()

    fun enqueueTest() {
        queue.add { id -> PrintJob(id, 0, 0, "test", SimpleDateFormat("HH:mm", Locale.ITALY).format(Date()), null, null, kind = "test") }
        AppLog.i("Pagina di prova in coda")
    }

    // ------------------------------------------------------------------ stampa

    private fun onPrinterStatus(st: PrinterStatus) {
        AppLog.i("Stato stampante: " + if (st.ok) "OK" else st.problem)
        refreshNotification()
        if (!st.ok && problemAlerted != st.problem) {
            problemAlerted = st.problem
            val msg = when (st.problem) {
                "carta" -> "🧻 La stampante ha finito la carta (o il coperchio è aperto)! Cambia il rotolo: la stampa riprende da sola."
                "surriscaldata" -> "🔥 La stampante è surriscaldata, faccio una pausa."
                "batteria" -> "🔋 Batteria della stampante scarica! Mettila in carica."
                else -> "⚠️ Problema stampante: ${st.problem}"
            }
            alert(msg)
        } else if (st.ok && problemAlerted != null) {
            problemAlerted = null
            alert("✅ Stampante di nuovo pronta, riprendo (in coda: ${queue.size()}).")
            queue.wake()
        }
    }

    private fun alert(text: String) {
        val api = tg ?: return
        Thread {
            val targets = if (prefs.alertsInGroup && prefs.chatId != 0L) listOf(prefs.chatId) else prefs.adminIdSet().toList()
            targets.forEach { runCatching { api.sendMessage(it, text, silent = false) } }
        }.start()
    }

    private fun printLoop() {
        var connectBackoff = 3000L
        var lastPing = 0L
        while (running) {
            try {
                // 1. stampante connessa?
                if (!printer.connected) {
                    refreshNotification()
                    if (disconnectedSince == 0L) disconnectedSince = System.currentTimeMillis()
                    if (!disconnectAlerted && queue.size() > 0 && System.currentTimeMillis() - disconnectedSince > 120_000) {
                        disconnectAlerted = true
                        alert("📴 Non riesco a collegarmi alla stampante da 2 minuti: è accesa e vicina al telefono? (in coda: ${queue.size()})")
                    }
                    if (prefs.printerMac.isBlank() || !printer.isBluetoothOn()) { queue.awaitWork(5000); continue }
                    if (printer.connect()) {
                        connectBackoff = 3000L
                        if (disconnectAlerted) alert("🔌 Stampante ricollegata, riprendo.")
                        disconnectedSince = 0L; disconnectAlerted = false
                        refreshNotification()
                    } else {
                        queue.awaitWork(connectBackoff)
                        connectBackoff = (connectBackoff * 2).coerceAtMost(30000)
                        continue
                    }
                }

                // 2. pausa / problemi / coda vuota
                val st = printer.lastStatus
                val job = queue.peek()
                if (prefs.paused || job == null || (st != null && !st.ok)) {
                    if (System.currentTimeMillis() - lastPing > (if (st != null && !st.ok) 5000 else 30000)) {
                        printer.requestStatus() // mantiene viva la connessione e aggiorna lo stato
                        lastPing = System.currentTimeMillis()
                    }
                    queue.awaitWork(2000)
                    continue
                }

                // 3. stampa
                printJob(job)
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                AppLog.e("Errore ciclo stampa", e)
                sleepQuiet(2000)
            }
        }
    }

    private fun printJob(job: PrintJob) {
        currentJob = "#${job.id} ${job.author}"
        refreshNotification()
        try {
            val img = if (job.kind == "test") {
                renderer.renderBanner("🎄 Buon Natale! 🎄", "Pagina di prova\n${printer.deviceName} · ${printer.proto}\nàèéìòù €  ★ ☃ ❄")
            } else {
                var photo: java.io.File? = null
                if (job.photoFileId != null) {
                    val f = queue.photoFile(job)
                    if (!f.exists()) {
                        val api = tg ?: throw IllegalStateException("Telegram non pronto per scaricare la foto")
                        api.download(job.photoFileId, f)
                    }
                    photo = f
                }
                renderer.renderMessage(job.author, job.time, job.text, photo)
            }
            AppLog.i("Stampo #${job.id} (${img.height} righe)")
            printer.print(img, prefs.density, prefs.feedLines)
            queue.remove(job)
            prefs.printedCount = prefs.printedCount + 1
            lastError = ""
            if (job.chatId != 0L && job.messageId != 0L) tg?.let { api -> Thread { api.setReaction(job.chatId, job.messageId, "✍") }.start() }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            job.attempts++
            AppLog.e("Stampa #${job.id} fallita (tentativo ${job.attempts})", e)
            if (job.attempts >= 4) {
                AppLog.e("Scarto il messaggio #${job.id} dopo 4 tentativi")
                queue.remove(job)
            } else {
                queue.update(job)
            }
            if (!printer.connected || e is IllegalStateException) printer.disconnect()
            sleepQuiet(2000)
        } finally {
            currentJob = ""
            refreshNotification()
        }
    }
}
