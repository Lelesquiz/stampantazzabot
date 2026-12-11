package it.natale.printerbot

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** Schermata di configurazione e monitoraggio. Costruita via codice per non avere layout XML. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var tokenEt: EditText
    private lateinit var adminsEt: EditText
    private lateinit var printerTv: TextView
    private lateinit var protoSp: Spinner
    private lateinit var widthEt: EditText
    private lateinit var densitySp: Spinner
    private lateinit var fontEt: EditText
    private lateinit var feedEt: EditText
    private lateinit var maxPhotoEt: EditText
    private lateinit var cooldownEt: EditText
    private lateinit var alertsCb: CheckBox
    private lateinit var autoStartCb: CheckBox
    private lateinit var statusTv: TextView
    private lateinit var logTv: TextView
    private lateinit var startBtn: Button

    private val logListener: () -> Unit = { ui.post { refreshLog() } }
    private val ticker = object : Runnable {
        override fun run() { refreshStatus(); ui.postDelayed(this, 2000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        setContentView(buildUi())
        loadFields()
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        AppLog.addListener(logListener)
        refreshLog()
        ui.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        AppLog.removeListener(logListener)
        ui.removeCallbacks(ticker)
        saveFields()
    }

    // ---------------------------------------------------------------- UI

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(t: String, bold: Boolean = false) = TextView(this).apply {
        text = t
        setPadding(0, dp(10), 0, dp(2))
        if (bold) { setTypeface(typeface, Typeface.BOLD); textSize = 16f }
    }

    private fun edit(hint: String, number: Boolean = false) = EditText(this).apply {
        this.hint = hint
        isSingleLine = true
        if (number) inputType = InputType.TYPE_CLASS_NUMBER
    }

    private fun button(t: String, on: () -> Unit) = Button(this).apply { text = t; setOnClickListener { on() } }

    private fun row(vararg v: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        v.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(24))
        }

        statusTv = TextView(this).apply { setTypeface(Typeface.MONOSPACE); textSize = 12f }
        startBtn = button("Avvia bot") { toggleService() }
        root.addView(label("Stato", true))
        root.addView(statusTv)
        root.addView(row(startBtn, button("Stampa prova") { testPrint() }))

        root.addView(label("Telegram", true))
        root.addView(label("Token del bot (da @BotFather)"))
        tokenEt = edit("123456:ABC...").also { it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
        root.addView(tokenEt)
        root.addView(label("ID utenti admin extra (separati da virgola) – gli admin del gruppo lo sono già"))
        adminsEt = edit("es. 12345678")
        root.addView(adminsEt)
        root.addView(button("Scollega gruppo") {
            prefs.chatId = 0; prefs.chatTitle = ""
            toast("Gruppo scollegato: scrivi /collega nel nuovo gruppo")
        })

        root.addView(label("Stampante", true))
        printerTv = TextView(this)
        root.addView(printerTv)
        root.addView(button("Cerca stampante Bluetooth") { scan() })
        root.addView(label("Protocollo"))
        protoSp = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("AUTO (consigliato)", "V5G (51 78 – cat printer)", "V5X (22 21 – MXW01)"))
        }
        root.addView(protoSp)
        root.addView(label("Densità di stampa"))
        densitySp = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, listOf("1 - chiara", "2 - media", "3 - scura"))
        }
        root.addView(densitySp)

        widthEt = edit("384", true); fontEt = edit("28", true); feedEt = edit("60", true)
        maxPhotoEt = edit("900", true); cooldownEt = edit("0", true)
        root.addView(row(label("Larghezza punti"), label("Testo px"), label("Avanzamento righe")))
        root.addView(row(widthEt, fontEt, feedEt))
        root.addView(row(label("Altezza max foto"), label("Pausa per utente (s)")))
        root.addView(row(maxPhotoEt, cooldownEt))
        alertsCb = CheckBox(this).apply { text = "Avvisi (carta finita, ecc.) nel gruppo" }
        autoStartCb = CheckBox(this).apply { text = "Avvia automaticamente all'accensione del telefono" }
        root.addView(alertsCb)
        root.addView(autoStartCb)
        root.addView(button("Salva impostazioni") { saveFields(); toast("Salvato") })
        root.addView(button("Escludi dall'ottimizzazione batteria") { askBatteryExemption(true) })

        root.addView(label("Registro", true))
        logTv = TextView(this).apply { setTypeface(Typeface.MONOSPACE); textSize = 10f; setTextIsSelectable(true) }
        root.addView(logTv)

        return ScrollView(this).apply { addView(root, MATCH_PARENT, WRAP_CONTENT) }
    }

    private fun loadFields() {
        tokenEt.setText(prefs.botToken)
        adminsEt.setText(prefs.adminIds)
        protoSp.setSelection(when (prefs.protocol) { "V5G" -> 1; "V5X" -> 2; else -> 0 })
        densitySp.setSelection(prefs.density - 1)
        widthEt.setText(prefs.widthDots.toString())
        fontEt.setText(prefs.fontSizePx.toString())
        feedEt.setText(prefs.feedLines.toString())
        maxPhotoEt.setText(prefs.maxPhotoHeight.toString())
        cooldownEt.setText(prefs.userCooldownSec.toString())
        alertsCb.isChecked = prefs.alertsInGroup
        autoStartCb.isChecked = prefs.autoStart
        refreshPrinterLabel()
    }

    private fun saveFields() {
        if (tokenEt.text.toString().trim() != prefs.botToken) {
            prefs.botToken = tokenEt.text.toString()
            prefs.updateOffset = 0
            BotService.instance?.reconnectTelegram()
        }
        prefs.adminIds = adminsEt.text.toString()
        prefs.protocol = when (protoSp.selectedItemPosition) { 1 -> "V5G"; 2 -> "V5X"; else -> "AUTO" }
        prefs.density = densitySp.selectedItemPosition + 1
        widthEt.text.toString().toIntOrNull()?.let { if (it in 64..1024 && it % 8 == 0) prefs.widthDots = it }
        fontEt.text.toString().toIntOrNull()?.let { prefs.fontSizePx = it }
        feedEt.text.toString().toIntOrNull()?.let { prefs.feedLines = it }
        maxPhotoEt.text.toString().toIntOrNull()?.let { prefs.maxPhotoHeight = it }
        cooldownEt.text.toString().toIntOrNull()?.let { prefs.userCooldownSec = it }
        prefs.alertsInGroup = alertsCb.isChecked
        prefs.autoStart = autoStartCb.isChecked
    }

    private fun refreshPrinterLabel() {
        printerTv.text = if (prefs.printerMac.isBlank()) "Nessuna stampante selezionata"
                         else "Selezionata: ${prefs.printerName} (${prefs.printerMac})"
    }

    private fun refreshStatus() {
        val s = BotService.instance
        startBtn.text = if (s != null) "Ferma bot" else "Avvia bot"
        val group = if (prefs.chatId != 0L) "Gruppo: ${prefs.chatTitle} (${prefs.chatId})" else "Gruppo: non collegato (scrivi /collega nel gruppo)"
        statusTv.text = (s?.statusText() ?: "Bot fermo") + "\n" + group
    }

    private fun refreshLog() {
        logTv.text = AppLog.text().lines().reversed().joinToString("\n")
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- azioni

    private fun toggleService() {
        saveFields()
        if (BotService.instance != null) { BotService.stop(this); return }
        if (!hasBtPermissions()) { askPermissions(); toast("Concedi i permessi Bluetooth"); return }
        if (prefs.botToken.isBlank()) { toast("Inserisci il token del bot"); return }
        askBatteryExemption(false)
        BotService.start(this)
    }

    private fun testPrint() {
        saveFields()
        if (BotService.instance == null) {
            if (!hasBtPermissions()) { askPermissions(); return }
            BotService.start(this)
        }
        startService(Intent(this, BotService::class.java).setAction(BotService.ACTION_TEST))
    }

    private fun btPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBtPermissions() = btPermissions().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun askPermissions() {
        val need = btPermissions().toMutableList()
        if (Build.VERSION.SDK_INT >= 33) need += Manifest.permission.POST_NOTIFICATIONS
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    @SuppressLint("BatteryLife")
    private fun askBatteryExemption(force: Boolean) {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) { if (force) toast("Già escluso dall'ottimizzazione batteria"); return }
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    @SuppressLint("MissingPermission")
    private fun scan() {
        if (!hasBtPermissions()) { askPermissions(); return }
        val adapter = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (adapter == null || !adapter.isEnabled) { toast("Accendi il Bluetooth"); return }
        val scanner = adapter.bluetoothLeScanner ?: return
        val found = LinkedHashMap<String, String>()
        val items = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.scanRecord?.deviceName ?: runCatching { r.device.name }.getOrNull() ?: return
                val mac = r.device.address
                if (found.containsKey(mac)) return
                found[mac] = name
                ui.post { items.add("$name  ($mac)  ${r.rssi} dBm") }
            }
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Stampanti trovate (accendi la stampante)")
            .setAdapter(items) { _, which ->
                val mac = found.keys.elementAt(which)
                prefs.printerMac = mac
                prefs.printerName = found[mac] ?: ""
                refreshPrinterLabel()
                AppLog.i("Stampante selezionata: ${prefs.printerName} $mac")
            }
            .setNegativeButton("Chiudi", null)
            .create()
        dlg.setOnDismissListener { runCatching { scanner.stopScan(cb) } }
        // il servizio tiene occupata la stampante: va fermato per vederla nella ricerca
        if (BotService.instance != null) toast("Se la stampante è già connessa al bot non compare: ferma il bot prima di cercare")
        scanner.startScan(cb)
        dlg.show()
        ui.postDelayed({ runCatching { scanner.stopScan(cb) } }, 15000)
    }
}
