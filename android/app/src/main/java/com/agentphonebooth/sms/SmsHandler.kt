package com.agentphonebooth.sms

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.provider.Telephony
import com.agentphonebooth.util.Log
import androidx.core.content.ContextCompat
import com.agentphonebooth.websocket.WebSocketClient
import java.util.UUID

/**
 * Handles SMS reading and sending.
 * Bridges SMS to/from the WebSocket backend.
 */
class SmsHandler(
    private val context: Context,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val resultTimeoutMs: Long = 15_000L,
    private val sendLifecycle: SmsSendLifecycle = SmsSendLifecycle(),
) {

    companion object {
        private const val TAG = "SmsHandler"
    }

    interface SmsListener {
        fun onSmsReceived(from: String, body: String, timestamp: Long)
    }

    private data class PendingSend(
        val receiver: BroadcastReceiver,
        val timeout: Runnable,
    )

    private var listener: SmsListener? = null
    private var webSocketClient: WebSocketClient? = null
    private val pendingSends = mutableMapOf<String, PendingSend>()

    fun setListener(listener: SmsListener) {
        this.listener = listener
    }

    fun setWebSocket(client: WebSocketClient) {
        this.webSocketClient = client
    }

    /**
     * Send an SMS message.
     * Requires SEND_SMS permission (granted via Magisk system app).
     */
    fun sendSms(to: String, body: String, onResult: (Boolean) -> Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "SMS send rejected: SEND_SMS permission is not granted")
            onResult(false)
            return
        }
        val cleanTo = to.replace(Regex("[\\s().-]"), "")
        if (!cleanTo.matches(Regex("^\\+?[0-9]{3,15}$"))) {
            onResult(false)
            return
        }
        if (body.isBlank() || body.length > 1600) {
            onResult(false)
            return
        }

        val token = UUID.randomUUID().toString()
        if (!sendLifecycle.start(token)) {
            onResult(false)
            return
        }
        val action = "${context.packageName}.SMS_SENT.$token"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                val extraError = intent?.getIntExtra("errorCode", Int.MIN_VALUE)
                Log.i(TAG, "SMS platform result for $cleanTo: $resultCode errorCode=$extraError")
                val result = sendLifecycle.platformResult(token, resultCode == Activity.RESULT_OK)
                finishPending(token)
                if (result.first) {
                    onResult(result.confirmed)
                }
            }
        }
        val timeout = Runnable {
            val result = sendLifecycle.timeout(token)
            finishPending(token)
            if (result.first) {
                Log.w(TAG, "SMS platform result missing; reporting unconfirmed timeout")
                onResult(false)
            }
        }
        try {
            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(action),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pendingSends[token] = PendingSend(receiver, timeout)
            val sentIntent = PendingIntent.getBroadcast(
                context,
                action.hashCode(),
                Intent(action).setPackage(context.packageName),
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_MUTABLE,
            )
            val subId = android.telephony.SubscriptionManager.getDefaultSmsSubscriptionId()
            val smsManager = if (
                subId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID
            ) {
                @Suppress("DEPRECATION")
                android.telephony.SmsManager.getSmsManagerForSubscriptionId(subId)
            } else {
                @Suppress("DEPRECATION")
                android.telephony.SmsManager.getDefault()
            }
            // Persist+send lets the default Messages app "upgrade" the SMS to RCS
            // (SMSDispatcher: requesting message upgrade via DMA). That path fails
            // for a non-default sender. Skip the provider write so telephony sends SMS.
            val parts = smsManager.divideMessage(body)
            if (parts.size <= 1) {
                smsManager.sendTextMessageWithoutPersisting(
                    cleanTo,
                    null,
                    body,
                    sentIntent,
                    null,
                )
            } else {
                val sentIntents = ArrayList<PendingIntent>(parts.size)
                for (index in parts.indices) {
                    if (index == parts.lastIndex) {
                        sentIntents.add(sentIntent)
                    } else {
                        sentIntents.add(
                            PendingIntent.getBroadcast(
                                context,
                                action.hashCode() + index + 1,
                                Intent("${action}.part$index").setPackage(context.packageName),
                                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE,
                            )
                        )
                    }
                }
                smsManager.sendMultipartTextMessage(
                    cleanTo,
                    null,
                    parts,
                    sentIntents,
                    null,
                )
            }
            handler.postDelayed(timeout, resultTimeoutMs)
            Log.i(
                TAG,
                "SMS submitted without persisting for $cleanTo (${body.length} chars) subId=$subId",
            )
        } catch (e: Exception) {
            val result = sendLifecycle.platformResult(token, false)
            finishPending(token)
            Log.e(TAG, "Failed to send SMS to $cleanTo", e)
            if (result.first) {
                onResult(false)
            }
        }
    }

    fun release() {
        sendLifecycle.releaseAll()
        pendingSends.keys.toList().forEach { finishPending(it) }
    }

    private fun finishPending(token: String) {
        val pending = pendingSends.remove(token) ?: return
        handler.removeCallbacks(pending.timeout)
        try {
            context.unregisterReceiver(pending.receiver)
        } catch (_: IllegalArgumentException) {
            // Already unregistered after a synchronous send failure or timeout.
        }
    }

    /**
     * Read recent SMS messages from a specific contact.
     */
    fun readSms(contactNumber: String, limit: Int = 20): List<SmsMessage> {
        val messages = mutableListOf<SmsMessage>()

        val uri = Uri.parse("content://sms")
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )

        val selection = "${Telephony.Sms.ADDRESS} = ?"
        val selectionArgs = arrayOf(contactNumber)
        val sortOrder = "${Telephony.Sms.DATE} DESC"

        context.contentResolver.query(uri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(Telephony.Sms._ID)
            val addressIndex = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIndex = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIndex = cursor.getColumnIndex(Telephony.Sms.DATE)
            val typeIndex = cursor.getColumnIndex(Telephony.Sms.TYPE)

            var count = 0
            while (cursor.moveToNext() && count < limit) {
                val type = cursor.getInt(typeIndex)
                messages.add(
                    SmsMessage(
                        id = cursor.getString(idIndex) ?: "",
                        direction = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) "outbound" else "inbound",
                        from = cursor.getString(addressIndex) ?: "",
                        body = cursor.getString(bodyIndex) ?: "",
                        timestamp = cursor.getLong(dateIndex)
                    )
                )
                count++
            }
        }

        return messages.reversed()  // Return in chronological order
    }

    /**
     * Read all recent SMS messages (inbox + sent).
     */
    fun readAllSms(limit: Int = 50): List<SmsMessage> {
        val messages = mutableListOf<SmsMessage>()

        val uri = Uri.parse("content://sms")
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE
        )

        val sortOrder = "${Telephony.Sms.DATE} DESC"

        context.contentResolver.query(uri, projection, null, null, sortOrder)?.use { cursor ->
            val idIndex = cursor.getColumnIndex(Telephony.Sms._ID)
            val addressIndex = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
            val bodyIndex = cursor.getColumnIndex(Telephony.Sms.BODY)
            val dateIndex = cursor.getColumnIndex(Telephony.Sms.DATE)
            val typeIndex = cursor.getColumnIndex(Telephony.Sms.TYPE)

            var count = 0
            while (cursor.moveToNext() && count < limit) {
                val type = cursor.getInt(typeIndex)
                messages.add(
                    SmsMessage(
                        id = cursor.getString(idIndex) ?: "",
                        direction = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) "outbound" else "inbound",
                        from = cursor.getString(addressIndex) ?: "",
                        body = cursor.getString(bodyIndex) ?: "",
                        timestamp = cursor.getLong(dateIndex)
                    )
                )
                count++
            }
        }

        return messages
    }

    /**
     * Notify backend about received SMS.
     */
    fun notifySmsReceived(
        from: String,
        body: String,
        timestamp: Long,
        inboundId: String = "",
    ): Boolean {
        listener?.onSmsReceived(from, body, timestamp)

        val data = mutableMapOf<String, Any>(
            "from" to from,
            "body" to body,
            "timestamp" to timestamp.toString(),
        )
        if (inboundId.isNotBlank()) {
            data["inbound_id"] = inboundId
        }
        return webSocketClient?.send(
            com.agentphonebooth.models.WsMessage(
                type = "sms_received",
                data = data,
            )
        ) ?: false
    }

    data class SmsMessage(
        val id: String,
        val direction: String,  // inbound | outbound
        val from: String,
        val body: String,
        val timestamp: Long
    )
}
