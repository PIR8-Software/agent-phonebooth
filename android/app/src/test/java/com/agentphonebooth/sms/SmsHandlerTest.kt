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
@Config(sdk = [28])
class SmsHandlerTest {
    @Test
    fun deniedSendPermissionRejectsBeforeRegisteringOrSubmitting() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(Manifest.permission.SEND_SMS)
        val context = object : ContextWrapper(app) {
            override fun registerReceiver(
                receiver: BroadcastReceiver?, filter: IntentFilter?, flags: Int
            ): Intent? = throw AssertionError("Denied SMS must not reach receiver registration")
        }
        val results = mutableListOf<Boolean>()

        SmsHandler(context).sendSms("+15555550123", "test fixture", results::add)

        assertEquals(listOf(false), results)
    }
}
