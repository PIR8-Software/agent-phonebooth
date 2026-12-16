package com.agentphonebooth.sms

import android.Manifest
import android.app.Activity
import android.os.PersistableBundle
import android.telephony.CarrierConfigManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.agentphonebooth.models.WsMessage
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import org.json.JSONObject
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSubscriptionManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CarrierMmsTest {
    private val id = "b".repeat(32)
    private val intro = "Résumé"
    private val to = "+12025550100"
    private fun file(pdf: Boolean, bytes: ByteArray) = mapOf(
        "name" to if (pdf) "document.pdf" else "intro.txt",
        "mime" to if (pdf) "application/pdf" else "text/plain",
        "base64" to Base64.getEncoder().encodeToString(bytes),
    )

    // Independently decode with Android's hidden parser in the JVM sandbox only.
    @Config(sdk = [35]) // API 28's hidden parser uses an ART-only arraycopy overload.
    @Test fun roundTripAosp() {
        for (pdf in listOf(true, false)) {
            val bytes = if (pdf) "%PDF-1.7\n%%EOF".toByteArray() else ByteArray(262144) { 65 }
            val attachment = file(pdf, bytes)
            val pdu = MmsPdu.encode(id, to, intro, attachment)
            val parser = Class.forName("com.google.android.mms.pdu.PduParser")
                .getConstructor(ByteArray::class.java, Boolean::class.javaPrimitiveType).newInstance(pdu, true)
            fun Any.get(name: String): Any = javaClass.getMethod(name).invoke(this)!!
            val req = parser.get("parse")
            assertEquals("SendReq", req.javaClass.simpleName)
            assertEquals(id, String(req.get("getTransactionId") as ByteArray))
            assertEquals(to, (req.get("getTo") as Array<*>).single()!!.get("getString"))
            val body = req.get("getBody")
            assertEquals(2, body.get("getPartsNum"))
            fun part(i: Int) = body.javaClass.getMethod("getPart", Int::class.javaPrimitiveType).invoke(body, i)!!
            assertEquals(intro, String(part(0).get("getData") as ByteArray))
            assertArrayEquals(bytes, part(1).get("getData") as ByteArray)
            assertEquals(attachment["name"], String(part(1).get("getName") as ByteArray))
            assertEquals(attachment["mime"], String(part(1).get("getContentType") as ByteArray))
            assertEquals("attachment", String(part(1).get("getContentDisposition") as ByteArray))
        }
    }

    @Test fun rejectionSurvivesRestartAndAck() {
        val app = RuntimeEnvironment.getApplication()
        SmsReceipts(app).use { it.unsupported(id) }
        SmsReceipts(app).use {
            assertEquals(true, it.snapshots().single().wire()["unsupported"])
            it.ack(id, 1)
            assertTrue(it.snapshots().isEmpty())
            assertFalse(it.reserve(id, 1, mms = true))
            assertNull(it.record(id, 0, false, 'S'))
        }
    }

    @Test fun carrierLimitProviderAndDelayedCallback() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(1)
        shadowOf(app.getSystemService(SubscriptionManager::class.java)).setActiveSubscriptionInfos(
            ShadowSubscriptionManager.SubscriptionInfoBuilder.newBuilder().setId(1).buildSubscriptionInfo())
        val tm = app.getSystemService(TelephonyManager::class.java)!!
        shadowOf(tm).setTelephonyManagerForSubscriptionId(1, tm)
        shadowOf(tm).setDataEnabled(true)
        val modem = shadowOf(SmsManager.getSmsManagerForSubscriptionId(1))
        val config = shadowOf(app.getSystemService(CarrierConfigManager::class.java))
        fun set(enabled: Boolean, size: Int) = config.setConfigForSubId(1, PersistableBundle().apply {
            putBoolean(CarrierConfigManager.KEY_CARRIER_CONFIG_APPLIED_BOOL, true)
            putBoolean(CarrierConfigManager.KEY_MMS_MMS_ENABLED_BOOL, enabled)
            putInt(CarrierConfigManager.KEY_MMS_MESSAGE_TEXT_MAX_SIZE_INT, -1)
            putInt(CarrierConfigManager.KEY_MMS_MAX_MESSAGE_SIZE_INT, size)
        })
        val f = file(true, "%PDF-1.7\n%%EOF".toByteArray())
        val fixture = JSONObject(javaClass.getResourceAsStream("/mms-contract.json")!!.bufferedReader().use { it.readText() })
        val adapter = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build().adapter(WsMessage::class.java)
        val command = adapter.fromJson(fixture.getJSONObject("request").toString())!!
        assertEquals("send_mms", command.type)
        val data = command.data
        val pdu = MmsPdu.encode(id, to, intro, f)
        val db = SmsReceipts(app)
        set(false, pdu.size)
        assertNull(CarrierMms.send(app, db, data))
        set(true, pdu.size - 1)
        assertNull(CarrierMms.send(app, db, data))
        assertNull(modem.lastSentMultimediaMessageParams)
        assertTrue(db.snapshots().isEmpty())
        set(true, pdu.size)
        assertEquals("U", CarrierMms.send(app, db, data)?.delivery)
        val request = requireNotNull(modem.lastSentMultimediaMessageParams)
        assertArrayEquals(pdu, app.contentResolver.openInputStream(request.contentUri)!!.use { it.readBytes() })
        db.close()
        modem.clearLastSentMultimediaMessageParams()
        requireNotNull(request.sentIntent).send(app, Activity.RESULT_OK, null)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        SmsReceipts(app).use {
            assertEquals("S", it.snapshots().single().sent)
            val response = WsMessage("command_result", it.snapshots().single().wire())
            assertEquals(adapter.fromJson(fixture.getJSONObject("response").toString()), adapter.fromJson(adapter.toJson(response)))
            assertEquals("S", CarrierMms.send(app, it, data)?.sent)
            assertNull(modem.lastSentMultimediaMessageParams)
        }
    }
}
