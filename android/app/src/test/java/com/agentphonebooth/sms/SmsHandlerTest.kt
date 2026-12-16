package com.agentphonebooth.sms

import android.Manifest
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Local JVM Android sandbox only: never submits an SMS to a device or modem. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [ThreePartModem::class])
class SmsHandlerTest {
    @Test
    fun requestsDistinctReceiptsForEveryPart() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS)
        org.robolectric.shadows.ShadowSubscriptionManager.setDefaultSmsSubscriptionId(1)
        val modem = shadowOf(android.telephony.SmsManager.getSmsManagerForSubscriptionId(1))
        val id = "a".repeat(32)
        val handler = SmsHandler(app)
        assertEquals("PPP", handler.sendSms("2025550100", "x".repeat(400), id)?.sent)
        val request = requireNotNull(modem.lastSentMultipartTextMessageParams)
        check(request.parts.size >= 3)
        assertEquals(request.parts.size, request.deliveryIntents?.distinct()?.size)
        assertEquals(request.parts.size, request.sentIntents.distinct().size)
        handler.release()
        modem.clearLastSentMultipartTextMessageParams()
        SmsReceipts(app).use { db ->
            db.record(id, 2, false, 'S')
            db.record(id, 0, false, 'S')
            assertEquals("SPS", db.snapshots(id).single().sent)
            db.record(id, 1, false, 'F')
            assertEquals(null, db.record(id, 1, false, 'S'))
            db.ack(id, 1)
            assertEquals("SFS", db.snapshots().single().sent)
        }
        assertEquals("SFS", SmsHandler(app).sendSms("2025550100", "x".repeat(400), id)?.sent)
        assertEquals(null, modem.lastSentMultipartTextMessageParams)
    }

    @Test
    fun reorderedDeliveryAndUnavailableReports() {
        val id = "c".repeat(32)
        SmsReceipts(RuntimeEnvironment.getApplication()).use { db ->
            check(db.reserve(id, 3))
            assertEquals(null, SmsReceiptReceiver.deliveryState(32))
            assertEquals('F', SmsReceiptReceiver.deliveryState(64))
            assertEquals('U', SmsReceiptReceiver.deliveryState(1))
            db.record(id, 1, true, 'U')
            for (index in listOf(2, 0, 1)) {
                db.record(id, index, true, requireNotNull(SmsReceiptReceiver.deliveryState(0)))
                db.record(id, index, false, 'S')
            }
            val final = db.snapshots(id).single()
            assertEquals(true, final.wire()["success"])
            assertEquals("DDD", final.delivery)
            db.ack(id, final.revision)
            check(db.snapshots().isEmpty())
            check(!db.reserve(id, 3))
        }
    }

    @Test
    fun deniedSendPermissionRejectsBeforeRegisteringOrSubmitting() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.SEND_SMS)
        val context = object : ContextWrapper(app) {
            override fun registerReceiver(
                receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int
            ): Intent? = throw AssertionError("Denied SMS must not reach receiver registration")
        }
        assertEquals(null, SmsHandler(context).sendSms("2025550100", "test fixture", "b".repeat(32)))
    }
}

@org.robolectric.annotation.Implements(android.telephony.SmsManager::class)
class ThreePartModem : org.robolectric.shadows.ShadowSmsManager() {
    @org.robolectric.annotation.Implementation
    fun divideMessage(text: String) = ArrayList(text.chunked(153))
}
