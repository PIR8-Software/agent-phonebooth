package com.agentphonebooth.sms

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.CarrierConfigManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.FileProvider
import java.io.File

internal object CarrierMms {
    private fun directory(context: Context) = File(context.cacheDir, "mms-outbox")
    fun cleanup(context: Context, id: String? = null) {
        if (id != null) {
            if (id.matches(Regex("[a-f0-9]{32}"))) File(directory(context), "$id.pdu").delete()
            return
        }
        val cutoff = System.currentTimeMillis() - 86_400_000L
        directory(context).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    @Suppress("DEPRECATION")
    private fun manager(context: Context, size: Int, textSize: Int): SmsManager? {
        if (listOf(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE).any {
                context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
            }) return null
        val sub = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (sub < 0 || context.getSystemService(SubscriptionManager::class.java)
                ?.activeSubscriptionInfoList?.none { it.subscriptionId == sub } != false) return null
        val config = context.getSystemService(CarrierConfigManager::class.java)?.getConfigForSubId(sub) ?: return null
        val textLimit = config.getInt(CarrierConfigManager.KEY_MMS_MESSAGE_TEXT_MAX_SIZE_INT, -1)
        if (!CarrierConfigManager.isConfigForIdentifiedCarrier(config) ||
            !config.getBoolean(CarrierConfigManager.KEY_MMS_MMS_ENABLED_BOOL) ||
            size > config.getInt(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT) ||
            (textLimit >= 0 && textSize > textLimit)) return null
        val radio = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(sub)
        if (radio?.isDataEnabled != true) return null
        return SmsManager.getSmsManagerForSubscriptionId(sub)
    }

    /** Null only before reservation. After Binder entry even an exception is ambiguous. */
    fun send(context: Context, db: SmsReceipts, data: Map<String, Any>): SmsReceipt? {
        val id = data["command_id"] as? String ?: return null
        db.snapshots(id).singleOrNull()?.let { return it }
        val (sms, pdu) = try {
            require(data.keys == setOf("command_id", "to", "body", "attachment"))
            val intro = data["body"] as String
            val bytes = MmsPdu.encode(id, data["to"] as String, intro, data["attachment"] as Map<*, *>)
            val manager = manager(context, bytes.size, intro.toByteArray().size) ?: return null
            manager to bytes
        } catch (_: Exception) { return null }
        if (!db.reserve(id, 1, mms = true)) return db.snapshots(id).single()
        val uri = try {
            val dir = directory(context).apply { mkdirs() }
            val file = File(dir, "$id.pdu").apply { writeBytes(pdu) }
            FileProvider.getUriForFile(context, "${context.packageName}.mms", file)
        } catch (_: Exception) {
            cleanup(context, id)
            return db.record(id, 0, false, 'F')
        }
        try {
            sms.sendMultimediaMessage(context, uri, null, null, SmsReceiptReceiver.callback(context, id, 0, false))
        } catch (_: Exception) {
            // Keep the PDU available for a delayed carrier read. Never retry.
        }
        return db.snapshots(id).single()
    }
}
