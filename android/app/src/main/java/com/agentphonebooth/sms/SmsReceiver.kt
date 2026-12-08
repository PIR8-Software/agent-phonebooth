package com.agentphonebooth.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.agentphonebooth.service.BridgeService

/** Forwards complete inbound SMS messages to the always-on bridge service. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return

        Telephony.Sms.Intents.getMessagesFromIntent(intent)
            .groupBy { it.originatingAddress.orEmpty() }
            .forEach { (sender, parts) ->
                if (sender.isBlank()) return@forEach
                val body = parts.joinToString(separator = "") { it.messageBody.orEmpty() }
                if (body.isBlank()) return@forEach
                val timestamp = parts.minOfOrNull { it.timestampMillis } ?: System.currentTimeMillis()
                BridgeService.forwardIncomingSms(context, sender, body, timestamp)
            }
    }
}
