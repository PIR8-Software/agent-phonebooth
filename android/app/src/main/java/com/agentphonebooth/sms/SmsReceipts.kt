package com.agentphonebooth.sms

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.telephony.SmsMessage

// Each position is a part: pending, sent/delivered, failed or unavailable.
internal data class SmsReceipt(val id: String, val sent: String, val delivery: String, val revision: Int) {
    fun wire() = if (sent == "X") mapOf(
        "command" to "send_sms", "command_id" to id, "revision" to revision,
        "success" to false, "unsupported" to true, "rejected" to true,
    ) else mapOf(
        "command" to "send_sms", "command_id" to id, "revision" to revision,
        "sent_parts" to sent, "delivery_parts" to delivery,
        "success" to sent.all { it == 'S' },
    )
}

/** Private outbox. Retain command IDs even after ACK: a replay must never submit again. */
internal class SmsReceipts(context: Context) : SQLiteOpenHelper(context.applicationContext, "sms-receipts.db", null, 1), java.io.Closeable {
    override fun onCreate(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE receipts(id TEXT PRIMARY KEY, sent TEXT, delivery TEXT, revision INTEGER, dirty INTEGER)"
    )
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unexpected schema")

    // Keep an unsupported MMS as a terminal tombstone even if connectivity changes.
    fun unsupported(id: String): SmsReceipt {
        writableDatabase.execSQL("INSERT OR IGNORE INTO receipts VALUES(?,'X','U',1,1)", arrayOf(id))
        return snapshots(id).single()
    }

    fun reserve(id: String, count: Int, mms: Boolean = false): Boolean {
        require(count in 1..64)
        val pending = "P".repeat(count)
        return writableDatabase.compileStatement("INSERT OR IGNORE INTO receipts VALUES(?,?,?,1,1)").use {
            it.bindAllArgsAsStrings(arrayOf(id, pending, if (mms) "U" else pending))
            it.executeInsert() != -1L
        }
    }

    fun snapshots(id: String? = null): List<SmsReceipt> = readableDatabase.rawQuery(
        "SELECT id,sent,delivery,revision FROM receipts WHERE " + if (id == null) "dirty=1" else "id=?",
        id?.let { arrayOf(it) }
    ).use { rows ->
        buildList {
            while (rows.moveToNext()) add(SmsReceipt(rows.getString(0), rows.getString(1), rows.getString(2), rows.getInt(3)))
        }
    }

    fun ack(id: String, revision: Int) = writableDatabase.execSQL(
        "UPDATE receipts SET dirty=0 WHERE id=? AND revision=?", arrayOf(id, revision)
    )

    fun record(id: String, index: Int, isDelivery: Boolean, value: Char): SmsReceipt? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val old = snapshots(id).singleOrNull() ?: return null
            if (old.sent == "X") return null
            val parts = if (isDelivery) old.delivery else old.sent
            if (index !in parts.indices || parts[index] !in "PU" || parts[index] == value) return null
            val column = if (isDelivery) "delivery" else "sent"
            db.execSQL("UPDATE receipts SET $column=?,revision=revision+1,dirty=1 WHERE id=?",
                arrayOf(parts.replaceRange(index, index + 1, value.toString()), id))
            val updated = snapshots(id).single()
            db.setTransactionSuccessful()
            return updated
        } finally {
            db.endTransaction()
        }
    }
}

class SmsReceiptReceiver : BroadcastReceiver() {
    companion object {
        @Volatile internal var publish: ((SmsReceipt) -> Unit)? = null

        internal fun callback(context: Context, id: String, index: Int, delivery: Boolean): PendingIntent {
            val kind = if (delivery) "delivery" else "sent"
            val intent = Intent(context, SmsReceiptReceiver::class.java)
                .setData(Uri.parse("smsreceipt://$kind/$id/$index"))
            // Delivery needs the telephony PDU and can receive intermediate status reports.
            val flags = if (delivery) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
            return PendingIntent.getBroadcast(context, 0, intent, flags)
        }

        internal fun deliveryState(status: Int): Char? = when (status) {
            0 -> 'D' // GSM TP-Status: received by recipient SME
            in 32..63 -> null // SMSC still trying
            in 64..127 -> 'F'
            else -> 'U' // forwarded, replaced, reserved or unknown
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val uri = intent.data ?: return
        if (uri.scheme != "smsreceipt" || uri.pathSegments.size != 2) return
        val (id, part) = uri.pathSegments
        val value = when (uri.host) {
            "sent" -> if (resultCode == Activity.RESULT_OK) 'S' else 'F'
            "delivery" -> {
                val status = runCatching {
                    if (resultCode != Activity.RESULT_OK || intent.getStringExtra("format") != "3gpp") return@runCatching -1
                    val pdu = intent.getByteArrayExtra("pdu") ?: return@runCatching -1
                    SmsMessage.createFromPdu(pdu, "3gpp")?.takeIf { it.isStatusReportMessage }?.status ?: -1
                }.getOrDefault(-1)
                deliveryState(status) ?: return
            }
            else -> return
        }
        val index = part.toIntOrNull() ?: return
        if (uri.host == "sent") CarrierMms.cleanup(context, id)
        SmsReceipts(context).use { it.record(id, index, uri.host == "delivery", value) }?.let { publish?.invoke(it) }
    }
}
