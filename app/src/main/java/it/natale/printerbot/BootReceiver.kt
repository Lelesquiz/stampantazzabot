package it.natale.printerbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Riavvia il servizio dopo un reboot o un aggiornamento dell'app, se richiesto. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (Prefs(ctx).autoStart) runCatching { BotService.start(ctx) }
    }
}
