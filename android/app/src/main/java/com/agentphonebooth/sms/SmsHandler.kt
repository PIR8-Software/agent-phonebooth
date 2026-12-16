package com.agentphonebooth.sms

import android.Manifest
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract
import android.provider.Telephony
import com.agentphonebooth.util.Log
import androidx.core.content.ContextCompat
import com.agentphonebooth.websocket.WebSocketClient

/**
 * Handles SMS reading and sending.
 * Bridges SMS to/from the WebSocket backend.
 */
class SmsHandler(
    private val context: Context,
) {

    companion object {
        private const val TAG = "SmsHandler"
    }

    interface SmsListener {
        fun onSmsReceived(from: String, body: String, timestamp: Long)
    }

    private var listener: SmsListener? = null
    private var webSocketClient: WebSocketClient? = null
    internal val receipts = SmsReceipts(context)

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
    internal fun sendSms(to: String, body: String, id: String): SmsReceipt? {
        if (!id.matches(Regex("[a-f0-9]{32}"))) return null
        receipts.snapshots(id).singleOrNull()?.let { return it }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "SMS send rejected: SEND_SMS permission is not granted")
            return null
        }
        val cleanTo = to.replace(Regex("[\\s().-]"), "")
        if (!cleanTo.matches(Regex("^\\+?[0-9]{3,15}$"))) {
            return null
        }
        if (body.isBlank() || body.length > 1600) {
            return null
        }

        try {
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
            if (!receipts.reserve(id, parts.size)) return receipts.snapshots(id).single()
            fun callbacks(delivery: Boolean) = parts.indices.mapTo(ArrayList<PendingIntent>()) {
                SmsReceiptReceiver.callback(context, id, it, delivery)
            }
            val sentIntents = callbacks(false)
            val deliveryIntents = callbacks(true)
            if (parts.size <= 1) {
                smsManager.sendTextMessageWithoutPersisting(
                    cleanTo,
                    null,
                    body,
                    sentIntents.single(),
                    deliveryIntents.single(),
                )
            } else {
                smsManager.sendMultipartTextMessage(
                    cleanTo,
                    null,
                    parts,
                    sentIntents,
                    deliveryIntents,
                )
            }
        } catch (e: Exception) {
            // Binder may have accepted the request. Never retry an ambiguous submission.
            Log.w(TAG, "SMS submission exception: ${e.javaClass.simpleName}")
        }
        return receipts.snapshots(id).singleOrNull()
    }

    fun release() {
        receipts.close()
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
