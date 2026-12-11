package it.natale.printerbot

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Client minimale per la Bot API di Telegram (solo HttpURLConnection + org.json). */
class Telegram(private val token: String) {

    private val base = "https://api.telegram.org/bot$token/"

    class ApiException(val code: Int, msg: String) : IOException(msg)

    private fun call(method: String, params: Map<String, Any?> = emptyMap(), readTimeoutMs: Int = 20000): JSONObject {
        val body = params.entries.filter { it.value != null }.joinToString("&") {
            it.key + "=" + URLEncoder.encode(it.value.toString(), "UTF-8")
        }
        val conn = URL(base + method).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = readTimeoutMs
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=utf-8")
            conn.outputStream.use { it.write(body.toByteArray()) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val txt = stream?.bufferedReader()?.use { it.readText() } ?: "{}"
            val json = JSONObject(txt)
            if (!json.optBoolean("ok")) throw ApiException(code, json.optString("description", "HTTP $code"))
            return json
        } finally {
            conn.disconnect()
        }
    }

    fun getMe(): JSONObject = call("getMe").getJSONObject("result")

    fun getUpdates(offset: Long, timeoutSec: Int = 50): JSONArray =
        call(
            "getUpdates",
            mapOf(
                "offset" to offset,
                "timeout" to timeoutSec,
                "allowed_updates" to "[\"message\"]",
            ),
            readTimeoutMs = (timeoutSec + 15) * 1000,
        ).getJSONArray("result")

    fun sendMessage(chatId: Long, text: String, replyTo: Long? = null, silent: Boolean = false) {
        call(
            "sendMessage",
            mapOf(
                "chat_id" to chatId,
                "text" to text,
                "reply_to_message_id" to replyTo,
                "allow_sending_without_reply" to true,
                "disable_notification" to silent,
            ),
        )
    }

    fun setReaction(chatId: Long, messageId: Long, emoji: String) {
        runCatching {
            call(
                "setMessageReaction",
                mapOf(
                    "chat_id" to chatId,
                    "message_id" to messageId,
                    "reaction" to "[{\"type\":\"emoji\",\"emoji\":\"$emoji\"}]",
                ),
            )
        }
    }

    fun getChatMemberStatus(chatId: Long, userId: Long): String =
        call("getChatMember", mapOf("chat_id" to chatId, "user_id" to userId))
            .getJSONObject("result").optString("status")

    fun setCommands() {
        val cmds = JSONArray()
        listOf(
            "stato" to "Stato di stampante e coda",
            "pausa" to "Mette in pausa la stampa (i messaggi restano in coda)",
            "riprendi" to "Riprende la stampa",
            "restart" to "Riconnette la stampante e riprende",
            "coda" to "Quanti messaggi in attesa",
            "svuota" to "Cancella la coda di stampa",
            "test" to "Stampa una pagina di prova",
            "densita" to "Intensita' di stampa 1-3",
            "foto" to "Stampa foto on/off",
            "testo" to "Stampa testi on/off",
            "collega" to "Collega questo gruppo alla stampante",
            "aiuto" to "Elenco comandi",
        ).forEach { (c, d) -> cmds.put(JSONObject().put("command", c).put("description", d)) }
        runCatching { call("setMyCommands", mapOf("commands" to cmds.toString())) }
    }

    /** Scarica un file (foto) nella destinazione indicata. */
    fun download(fileId: String, dest: File) {
        val path = call("getFile", mapOf("file_id" to fileId)).getJSONObject("result").getString("file_path")
        val conn = URL("https://api.telegram.org/file/bot$token/$path").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            if (conn.responseCode != 200) throw IOException("download HTTP ${conn.responseCode}")
            val tmp = File(dest.path + ".part")
            conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            if (!tmp.renameTo(dest)) throw IOException("rename fallito")
        } finally {
            conn.disconnect()
        }
    }
}
