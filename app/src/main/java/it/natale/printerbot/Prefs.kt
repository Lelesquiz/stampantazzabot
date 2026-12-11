package it.natale.printerbot

import android.content.Context
import android.content.SharedPreferences

/** Impostazioni persistenti dell'app. */
class Prefs(ctx: Context) {
    private val sp: SharedPreferences = ctx.getSharedPreferences("printerbot", Context.MODE_PRIVATE)

    var botToken: String
        get() = sp.getString("bot_token", "")!!.trim()
        set(v) = sp.edit().putString("bot_token", v.trim()).apply()

    /** Chat (gruppo) da stampare. 0 = non ancora collegato: si collega con /collega. */
    var chatId: Long
        get() = sp.getLong("chat_id", 0L)
        set(v) = sp.edit().putLong("chat_id", v).apply()

    var chatTitle: String
        get() = sp.getString("chat_title", "")!!
        set(v) = sp.edit().putString("chat_title", v).apply()

    /** ID utenti Telegram amministratori (oltre agli admin del gruppo), separati da virgola. */
    var adminIds: String
        get() = sp.getString("admin_ids", "")!!
        set(v) = sp.edit().putString("admin_ids", v.trim()).apply()

    var printerMac: String
        get() = sp.getString("printer_mac", "")!!
        set(v) = sp.edit().putString("printer_mac", v.trim().uppercase()).apply()

    var printerName: String
        get() = sp.getString("printer_name", "")!!
        set(v) = sp.edit().putString("printer_name", v).apply()

    /** AUTO, V5G (protocollo 51 78) o V5X (protocollo 22 21, schede MXW01). */
    var protocol: String
        get() = sp.getString("protocol", "AUTO")!!
        set(v) = sp.edit().putString("protocol", v).apply()

    /** Larghezza testina in punti (384 = 48 mm a 203 dpi). */
    var widthDots: Int
        get() = sp.getInt("width_dots", 384)
        set(v) = sp.edit().putInt("width_dots", v).apply()

    /** 1 = chiara, 2 = media, 3 = scura. */
    var density: Int
        get() = sp.getInt("density", 2)
        set(v) = sp.edit().putInt("density", v.coerceIn(1, 3)).apply()

    var fontSizePx: Int
        get() = sp.getInt("font_size", 28)
        set(v) = sp.edit().putInt("font_size", v.coerceIn(14, 80)).apply()

    var printPhotos: Boolean
        get() = sp.getBoolean("print_photos", true)
        set(v) = sp.edit().putBoolean("print_photos", v).apply()

    var printTexts: Boolean
        get() = sp.getBoolean("print_texts", true)
        set(v) = sp.edit().putBoolean("print_texts", v).apply()

    var paused: Boolean
        get() = sp.getBoolean("paused", false)
        set(v) = sp.edit().putBoolean("paused", v).apply()

    /** Avvisi (carta finita, ecc.) scritti nel gruppo. */
    var alertsInGroup: Boolean
        get() = sp.getBoolean("alerts_in_group", true)
        set(v) = sp.edit().putBoolean("alerts_in_group", v).apply()

    /** Righe bianche di avanzamento carta dopo ogni messaggio. */
    var feedLines: Int
        get() = sp.getInt("feed_lines", 60)
        set(v) = sp.edit().putInt("feed_lines", v.coerceIn(0, 400)).apply()

    /** Altezza massima di una foto, in punti (evita strisciate infinite). */
    var maxPhotoHeight: Int
        get() = sp.getInt("max_photo_h", 900)
        set(v) = sp.edit().putInt("max_photo_h", v.coerceIn(100, 4000)).apply()

    /** Secondi minimi tra due messaggi stampati dello stesso utente (0 = nessun limite). */
    var userCooldownSec: Int
        get() = sp.getInt("user_cooldown", 0)
        set(v) = sp.edit().putInt("user_cooldown", v.coerceIn(0, 3600)).apply()

    var updateOffset: Long
        get() = sp.getLong("update_offset", 0L)
        set(v) = sp.edit().putLong("update_offset", v).apply()

    var printedCount: Int
        get() = sp.getInt("printed_count", 0)
        set(v) = sp.edit().putInt("printed_count", v).apply()

    var autoStart: Boolean
        get() = sp.getBoolean("auto_start", false)
        set(v) = sp.edit().putBoolean("auto_start", v).apply()

    fun adminIdSet(): Set<Long> =
        adminIds.split(',', ' ', ';').mapNotNull { it.trim().toLongOrNull() }.toSet()
}
