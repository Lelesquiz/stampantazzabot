package it.natale.printerbot

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Connessione BLE alla stampante + invio dei lavori.
 * Le chiamate bloccanti (connect, print) vanno fatte da un thread di lavoro, mai dal main thread.
 */
@SuppressLint("MissingPermission")
class BlePrinter(private val ctx: Context, private val prefs: Prefs) {

    companion object {
        val SVC_AE30: UUID = UUID.fromString("0000ae30-0000-1000-8000-00805f9b34fb")
        val CH_AE01: UUID = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb")
        val CH_AE02: UUID = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb")
        val CH_AE03: UUID = UUID.fromString("0000ae03-0000-1000-8000-00805f9b34fb")
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }

    enum class Proto { V5G, V5X }

    @Volatile var connected = false; private set
    @Volatile var proto: Proto? = null; private set
    @Volatile var lastStatus: PrinterStatus? = null; private set
    @Volatile var deviceName: String = ""; private set

    /** Chiamato quando lo stato (carta, batteria...) cambia. */
    var onStatus: ((PrinterStatus) -> Unit)? = null
    var onDisconnected: (() -> Unit)? = null

    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    private var gatt: BluetoothGatt? = null
    private var chCmd: BluetoothGattCharacteristic? = null
    private var chData: BluetoothGattCharacteristic? = null
    private var mtu = 23

    private val connectSem = Semaphore(0)
    private val opSem = Semaphore(0)         // completamento scrittura / descrittore / mtu
    @Volatile private var lastOpOk = true
    private val notifications = LinkedBlockingQueue<ByteArray>()
    private val flowLock = Object()
    @Volatile private var flowPaused = false
    @Volatile private var servicesReady = false

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLog.i("BLE stato connessione: status=$status stato=$newState")
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                g.requestMtu(247)
            } else {
                val was = connected
                connected = false
                servicesReady = false
                runCatching { g.close() }
                if (gatt === g) gatt = null
                connectSem.release()
                opSem.release()
                synchronized(flowLock) { flowPaused = false; flowLock.notifyAll() }
                if (was) onDisconnected?.invoke()
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            AppLog.i("BLE MTU=$mtu")
            g.discoverServices()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            servicesReady = status == BluetoothGatt.GATT_SUCCESS
            connectSem.release()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            lastOpOk = status == BluetoothGatt.GATT_SUCCESS
            opSem.release()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            lastOpOk = status == BluetoothGatt.GATT_SUCCESS
            opSem.release()
        }

        @Deprecated("API < 33")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION")
            handleNotify(c.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotify(value)
        }
    }

    private fun handleNotify(b: ByteArray) {
        val h = b.hex()
        if (V5g.isFlowPause(b) || V5x.isFlowPause(b)) {
            flowPaused = true
            return
        }
        if (V5g.isFlowResume(b) || V5x.isFlowResume(b)) {
            synchronized(flowLock) { flowPaused = false; flowLock.notifyAll() }
            return
        }
        AppLog.i("BLE <- $h")
        // sfida di autenticazione delle schede MXW01: si risponde subito
        if (V5x.cmdOf(b) == 0xB3) {
            V5x.authResponse(b)?.let { resp -> Thread { runCatching { writeCmd(resp) } }.start() }
        } else if (V5x.cmdOf(b) == 0xA6) {
            Thread { runCatching { writeCmd(V5x.ACK_A6) } }.start()
        }
        val st = V5g.parseStatus(b) ?: V5x.parseStatus(b)
        if (st != null) {
            val changed = st.ok != lastStatus?.ok || st.problem != lastStatus?.problem
            lastStatus = st
            if (changed) onStatus?.invoke(st)
        }
        notifications.offer(b)
    }

    fun isBluetoothOn() = adapter?.isEnabled == true

    /** Connette (bloccante). Ritorna true se pronta a stampare. */
    @Synchronized
    fun connect(): Boolean {
        if (connected && gatt != null) return true
        val mac = prefs.printerMac
        if (mac.isBlank()) { AppLog.w("Nessuna stampante selezionata"); return false }
        val ad = adapter ?: return false
        if (!ad.isEnabled) { AppLog.w("Bluetooth spento"); return false }
        disconnect()
        val dev: BluetoothDevice = ad.getRemoteDevice(mac)
        connectSem.drainPermits()
        servicesReady = false
        mtu = 23
        AppLog.i("Connessione a $mac...")
        val g = if (Build.VERSION.SDK_INT >= 23) dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
                else dev.connectGatt(ctx, false, cb)
        gatt = g
        if (!connectSem.tryAcquire(25, TimeUnit.SECONDS) || !servicesReady) {
            AppLog.w("Connessione fallita")
            disconnect()
            return false
        }
        deviceName = (runCatching { dev.name }.getOrNull() ?: prefs.printerName).orEmpty()
        if (!setupCharacteristics(g)) { disconnect(); return false }
        connected = true
        detectProtocol()
        AppLog.i("Stampante pronta: $deviceName protocollo=$proto MTU=$mtu")
        return true
    }

    private fun setupCharacteristics(g: BluetoothGatt): Boolean {
        val svc = g.getService(SVC_AE30)
        var notify: BluetoothGattCharacteristic? = null
        if (svc != null) {
            chCmd = svc.getCharacteristic(CH_AE01)
            notify = svc.getCharacteristic(CH_AE02)
            val ae03 = svc.getCharacteristic(CH_AE03)
            chData = if (ae03 != null && ae03.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) ae03 else null
        }
        // ripiego generico, come getGattService() di Fun Print
        if (chCmd == null || notify == null) {
            for (s in g.services) for (c in s.characteristics) {
                val p = c.properties
                if (chCmd == null && p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0) chCmd = c
                if (notify == null && p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) notify = c
            }
        }
        val services = g.services.joinToString { s -> s.uuid.toString().substring(4, 8) + "[" + s.characteristics.joinToString(",") { it.uuid.toString().substring(4, 8) + ":" + it.properties } + "]" }
        AppLog.i("Servizi: $services")
        if (chCmd == null) { AppLog.e("Caratteristica di scrittura non trovata"); return false }
        notify?.let { enableNotify(g, it) }
        return true
    }

    private fun enableNotify(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(CCCD) ?: return
        val v = if (c.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0)
            BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        opSem.drainPermits()
        if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, v)
        else {
            @Suppress("DEPRECATION")
            d.value = v
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }
        opSem.tryAcquire(3, TimeUnit.SECONDS)
    }

    /** Capisce se e' una stampante 51 78 (V5G) o 22 21 (V5X), interrogandola. */
    private fun detectProtocol() {
        val forced = prefs.protocol
        val name = deviceName.uppercase().replace(" ", "")
        proto = when {
            forced == "V5G" -> Proto.V5G
            forced == "V5X" -> Proto.V5X
            name.startsWith("MXW") || name == "C17" || name == "X1" || name == "X2" -> Proto.V5X
            else -> null
        }
        if (proto == null) {
            notifications.clear()
            if (chData != null) {
                writeCmd(V5x.GET_STATUS)
                if (waitNotify(1500) { V5x.cmdOf(it) == 0xA1 } != null) proto = Proto.V5X
            }
            if (proto == null) {
                writeCmd(V5g.GET_STATUS)
                proto = if (waitNotify(1500) { it.size > 2 && it[0] == 0x51.toByte() && it[1] == 0x78.toByte() } != null) Proto.V5G
                        else if (chData != null) Proto.V5X else Proto.V5G
            }
        }
        if (proto == Proto.V5X) {
            writeCmd(V5x.GET_VERSION)
            Thread.sleep(300)
            writeCmd(V5x.GET_STATUS)
        } else {
            writeCmd(V5g.GET_STATUS)
        }
        Thread.sleep(300)
    }

    private fun waitNotify(ms: Long, pred: (ByteArray) -> Boolean): ByteArray? {
        val end = System.currentTimeMillis() + ms
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) return null
            val b = notifications.poll(left, TimeUnit.MILLISECONDS) ?: return null
            if (pred(b)) return b
        }
    }

    fun disconnect() {
        val g = gatt
        gatt = null
        connected = false
        if (g != null) {
            runCatching { g.disconnect() }
            runCatching { g.close() }
        }
        chCmd = null; chData = null
    }

    fun requestStatus() {
        if (!connected) return
        runCatching { writeCmd(if (proto == Proto.V5X) V5x.GET_STATUS else V5g.GET_STATUS) }
    }

    @Synchronized
    private fun writeRaw(c: BluetoothGattCharacteristic, data: ByteArray): Boolean {
        val g = gatt ?: return false
        repeat(20) {
            opSem.drainPermits()
            val started = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                c.value = data
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
            if (started) {
                opSem.tryAcquire(2, TimeUnit.SECONDS)
                return lastOpOk
            }
            Thread.sleep(15) // stack occupato: riprova
            if (gatt == null) return false
        }
        return false
    }

    private fun writeCmd(data: ByteArray) {
        val c = chCmd ?: throw IllegalStateException("non connessa")
        if (!writeRaw(c, data)) throw IllegalStateException("scrittura fallita")
    }

    /** Invia un flusso a pacchetti, rispettando il controllo di flusso della stampante. */
    private fun writeStream(c: BluetoothGattCharacteristic, data: ByteArray, intervalMs: Long) {
        val chunk = (mtu - 3).coerceIn(20, 180)
        var off = 0
        while (off < data.size) {
            synchronized(flowLock) {
                val until = System.currentTimeMillis() + 15000
                while (flowPaused && connected && System.currentTimeMillis() < until) flowLock.wait(500)
                flowPaused = false
            }
            if (!connected) throw IllegalStateException("stampante disconnessa durante la stampa")
            val n = minOf(chunk, data.size - off)
            if (!writeRaw(c, data.copyOfRange(off, off + n))) throw IllegalStateException("scrittura fallita")
            off += n
            if (intervalMs > 0) Thread.sleep(intervalMs)
        }
    }

    /** Stampa un'immagine (bloccante). Lancia eccezione in caso di errore. */
    fun print(img: MonoImage, density: Int, feedLines: Int) {
        if (!connected) throw IllegalStateException("stampante non connessa")
        notifications.clear()
        when (proto) {
            Proto.V5X -> printV5x(img, density, feedLines)
            else -> {
                val job = V5g.buildJob(img, density, feedLines)
                writeStream(chCmd!!, job, 20)
                // la stampante bufferizza: attende circa il tempo meccanico prima del prossimo lavoro
                Thread.sleep((img.height + feedLines) * 3L + 400)
            }
        }
    }

    private fun printV5x(img: MonoImage, density: Int, feedLines: Int) {
        val dataCh = chData ?: chCmd!!
        // righe minime richieste dalle MXW01 + avanzamento carta come righe bianche
        val blank = ByteArray(img.bytesPerRow)
        val rows = ArrayList(img.rows)
        repeat(feedLines) { rows.add(blank) }
        while (rows.size < 90) rows.add(blank)
        writeCmd(V5x.intensity(density))
        Thread.sleep(100)
        notifications.clear()
        writeCmd(V5x.printRequest(rows.size))
        val ack = waitNotify(4000) { V5x.cmdOf(it) == 0xA9 }
        if (ack != null && !V5x.printRequestAccepted(ack)) throw IllegalStateException("la stampante ha rifiutato il lavoro (${ack.hex()})")
        val buf = java.io.ByteArrayOutputStream(rows.size * img.bytesPerRow)
        rows.forEach { buf.write(it) }
        writeStream(dataCh, buf.toByteArray(), 30)
        writeCmd(V5x.FLUSH)
        val done = waitNotify(15000L + rows.size * 15L) { V5x.cmdOf(it) == 0xAA }
        if (done == null) AppLog.w("Nessuna conferma di fine stampa (AA)")
    }
}
