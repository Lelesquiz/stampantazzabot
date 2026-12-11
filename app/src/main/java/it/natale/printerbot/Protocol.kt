package it.natale.printerbot

import java.io.ByteArrayOutputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Immagine monocromatica pronta per la testina.
 * Ogni riga e' lunga width/8 byte; bit = 1 -> punto nero.
 * Ordine dei bit LSB-first: il pixel x finisce nel bit (x % 8) del byte x / 8
 * (cosi' fanno sia V5g.eachLinePixToCmdB sia getBitMapHexForV5xDotPrint in Fun Print).
 */
class MonoImage(val width: Int, val rows: List<ByteArray>) {
    val height get() = rows.size
    val bytesPerRow get() = width / 8
}

object Crc8 {
    // CRC-8, polinomio 0x07, init 0 (tabella CHECKSUM_TABLE di ConvertUtils)
    private val TABLE = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) ((c shl 1) xor 0x07) and 0xFF else (c shl 1) and 0xFF }
            t[i] = c
        }
    }

    fun of(data: ByteArray, off: Int = 0, len: Int = data.size): Byte {
        var c = 0
        for (i in off until off + len) c = TABLE[(c xor data[i].toInt()) and 0xFF]
        return c.toByte()
    }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

fun hexToBytes(s: String): ByteArray {
    val clean = s.replace(" ", "")
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

/** Stato decodificato dalle notifiche della stampante. */
data class PrinterStatus(
    val ok: Boolean,
    val problem: String? = null,   // "carta", "surriscaldata", "batteria"
    val battery: Int? = null,
    val temperature: Int? = null,
)

/**
 * Protocollo "V5G" (stampanti tipo "cat printer": MX0x, GT01, C18...).
 * Frame: 51 78 CMD 00 LEN_L LEN_H DATA... CRC8(DATA) FF
 */
object V5g {
    private fun frame(cmd: Int, data: ByteArray): ByteArray {
        val out = ByteArray(8 + data.size)
        out[0] = 0x51; out[1] = 0x78; out[2] = cmd.toByte(); out[3] = 0
        out[4] = (data.size and 0xFF).toByte(); out[5] = (data.size shr 8).toByte()
        System.arraycopy(data, 0, out, 6, data.size)
        out[6 + data.size] = Crc8.of(data)
        out[7 + data.size] = 0xFF.toByte()
        return out
    }

    val GET_STATUS = frame(0xA3, byteArrayOf(0))
    private val LATTICE_START = hexToBytes("5178A6000B00AA551738445F5F5F44382CA1FF")
    private val LATTICE_END = hexToBytes("5178A6000B00AA5517000000000000001711FF")

    private fun quality(q: Int) = frame(0xA4, byteArrayOf((0x30 + q.coerceIn(1, 5)).toByte()))
    private fun energy(e: Int) = frame(0xAF, byteArrayOf((e and 0xFF).toByte(), (e shr 8 and 0xFF).toByte()))
    private fun printModeImage() = frame(0xBE, byteArrayOf(0))
    private fun speed(s: Int) = frame(0xBD, byteArrayOf(s.toByte()))
    private fun feed(lines: Int) = frame(0xA1, byteArrayOf((lines and 0xFF).toByte(), (lines shr 8 and 0xFF).toByte()))
    private fun line(row: ByteArray) = frame(0xA2, row)

    /** Sequenza completa di stampa, ricostruita da V5g.getPrintData + ble.js di Fun Print. */
    fun buildJob(img: MonoImage, density: Int, feedLines: Int): ByteArray {
        val (q, e) = when (density) {
            1 -> 3 to 8000
            3 -> 5 to 18000
            else -> 4 to 12000
        }
        val sp = 10
        val out = ByteArrayOutputStream()
        out.write(GET_STATUS)
        out.write(quality(q))
        out.write(LATTICE_START)
        out.write(energy(e))
        out.write(printModeImage())
        out.write(speed(sp))
        for (r in img.rows) out.write(line(r))
        out.write(speed(sp))
        var f = feedLines
        while (f > 0) { val n = minOf(f, 255); out.write(feed(n)); f -= n }
        out.write(LATTICE_END)
        out.write(GET_STATUS)
        return out.toByteArray()
    }

    /** Notifiche: flusso dati (AE) e stato (A3). */
    fun isFlowPause(b: ByteArray) = b.hex() == "5178ae0101001070ff"
    fun isFlowResume(b: ByteArray) = b.hex() == "5178ae0101000000ff"

    fun parseStatus(b: ByteArray): PrinterStatus? {
        if (b.size < 9 || b[0] != 0x51.toByte() || b[1] != 0x78.toByte() || b[2] != 0xA3.toByte()) return null
        return when (b[6].toInt() and 0xFF) {
            0x00 -> PrinterStatus(true)
            0x01, 0x09 -> PrinterStatus(false, "carta")
            0x04 -> PrinterStatus(false, "surriscaldata")
            0x08 -> PrinterStatus(false, "batteria")
            else -> PrinterStatus(true)
        }
    }
}

/**
 * Protocollo "V5X" (schede MXW01, C17, X1, X2...).
 * Frame comandi: 22 21 CMD 00 LEN_L LEN_H DATA... CRC8(DATA) FF  -> caratteristica AE01
 * Dati immagine (righe nude da 48 byte)                           -> caratteristica AE03
 */
object V5x {
    private fun frame(cmd: Int, data: ByteArray): ByteArray {
        val out = ByteArray(8 + data.size)
        out[0] = 0x22; out[1] = 0x21; out[2] = cmd.toByte(); out[3] = 0
        out[4] = (data.size and 0xFF).toByte(); out[5] = (data.size shr 8).toByte()
        System.arraycopy(data, 0, out, 6, data.size)
        out[6 + data.size] = Crc8.of(data)
        out[7 + data.size] = 0xFF.toByte()
        return out
    }

    val GET_STATUS = frame(0xA1, byteArrayOf(0))
    val GET_VERSION = hexToBytes("2221b1000000000000")
    val ACK_A6 = hexToBytes("2221A70000000000")
    val FLUSH = frame(0xAD, byteArrayOf(0))

    fun intensity(density: Int): ByteArray {
        // valori "text" di v5x_print.js (testina alta tensione): 88 / 93 / 98
        val v = when (density) { 1 -> 80; 3 -> 100; else -> 93 }
        return frame(0xA2, byteArrayOf(v.toByte()))
    }

    /** Richiesta di stampa: numero di righe + 0x30 (48 byte/riga) + modo 0 (punti). */
    fun printRequest(lines: Int) =
        frame(0xA9, byteArrayOf((lines and 0xFF).toByte(), (lines shr 8 and 0xFF).toByte(), 0x30, 0x00))

    fun cmdOf(b: ByteArray): Int =
        if (b.size >= 3 && b[0] == 0x22.toByte() && b[1] == 0x21.toByte()) b[2].toInt() and 0xFF else -1

    fun isFlowPause(b: ByteArray) = b.hex().let { it == "2221ae0101001070ff" || it == "2221a800010020e0ff" || it == "2221ae0001000000" }
    fun isFlowResume(b: ByteArray) = b.hex().let { it == "2221ae0101000000ff" || it == "2221a80001003090ff" || it == "2221ae0001001000" }

    /** Risposta A1: [6]=stato lavoro, [9]=batteria, [10]=temperatura, [12]=00 ok / 01 errore, [13]=codice. */
    fun parseStatus(b: ByteArray): PrinterStatus? {
        if (cmdOf(b) != 0xA1 || b.size < 14) return null
        val bat = b[9].toInt() and 0xFF
        val temp = b[10].toInt() and 0xFF
        if (b[12].toInt() == 0) return PrinterStatus(true, null, bat, temp)
        val p = when (b[13].toInt() and 0xFF) {
            0x01, 0x09 -> "carta"
            0x04 -> "surriscaldata"
            0x08 -> "batteria"
            else -> "errore ${"%02x".format(b[13])}"
        }
        return PrinterStatus(false, p, bat, temp)
    }

    /** Esito della richiesta A9: true se la stampante accetta il lavoro. */
    fun printRequestAccepted(b: ByteArray): Boolean = b.size >= 2 && b[b.size - 2].toInt() == 0

    /**
     * Risposta alla sfida B3 della stampante (get_sign_cmd_for_mxw01 in Fun Print):
     * XOR con chiave dipendente dall'orario + HMAC-SHA256 testuale.
     */
    fun authResponse(notify: ByteArray): ByteArray? {
        if (notify.size < 16) return null
        val challenge = notify.copyOfRange(6, 16)
        val t = (System.currentTimeMillis().toString()).takeLast(4)
        val iHex = "%02x".format(t.substring(0, 2).toInt())
        val aHex = "%02x".format(t.substring(2, 4).toInt())
        val r = intArrayOf(169, aHex.toInt(16), 211, 3, 120, 182, 21, iHex.toInt(16), 234, 130)
        val key = "93${iHex}e8ae5e93d79683dcaf9e${aHex}3ede35"
        val l = StringBuilder()
        for (g in 0 until 10) l.append("%02x".format((challenge[g].toInt() and 0xFF) xor r[g]))
        val msg = l.toString().uppercase()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val u = mac.doFinal(msg.toByteArray(Charsets.UTF_8)).hex().uppercase()
        val d = u.substring(0, 2)
        val h = u.substring(2, u.length - 8)
        val p = u.substring(u.length - 6)
        return hexToBytes(("2221B3002200$d$aHex$h$iHex${p}00FF").uppercase())
    }
}
