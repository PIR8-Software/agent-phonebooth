package com.agentphonebooth.call

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.agentphonebooth.util.Log

/** Executes the phone-control commands received from the backend. */
class TelephonyController(private val context: Context) {
    private val telecomManager =
        context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
    private val telephonyManager =
        context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun answerCall(): Boolean {
        if (currentCallState() != TelephonyManager.CALL_STATE_RINGING) return false
        return runVoidTelecomAction { telecomManager.acceptRingingCall() }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun rejectCall(): Boolean {
        if (currentCallState() != TelephonyManager.CALL_STATE_RINGING) return false
        return runBooleanTelecomAction { telecomManager.endCall() }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun endCall(): Boolean {
        if (currentCallState() == TelephonyManager.CALL_STATE_IDLE) return false
        return runBooleanTelecomAction { telecomManager.endCall() }
    }

    @SuppressLint("MissingPermission")
    fun dialNumber(number: String): Boolean {
        if (!hasPermission(Manifest.permission.CALL_PHONE)) return false
        val clean = number.trim()
        if (!clean.matches(Regex("^\\+?[0-9]{3,15}$"))) return false

        return try {
            if (isEmergencyNumber(clean)) return false
            telecomManager.placeCall(Uri.fromParts("tel", clean, null), Bundle.EMPTY)
            true
        } catch (e: Exception) {
            Log.w("TelephonyController", "dialNumber failed", e)
            false
        }
    }

    private inline fun runVoidTelecomAction(action: () -> Unit): Boolean {
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        return try {
            action()
            true
        } catch (e: Exception) {
            Log.w("TelephonyController", "telecom void action failed", e)
            false
        }
    }

    private inline fun runBooleanTelecomAction(action: () -> Boolean): Boolean {
        if (!hasPermission(Manifest.permission.ANSWER_PHONE_CALLS)) return false
        return try {
            action()
        } catch (e: Exception) {
            Log.w("TelephonyController", "telecom boolean action failed", e)
            false
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    private fun currentCallState(): Int {
        if (!hasPermission(Manifest.permission.READ_PHONE_STATE)) {
            return TelephonyManager.CALL_STATE_IDLE
        }
        return telephonyManager.callState
    }

    @Suppress("DEPRECATION")
    private fun isEmergencyNumber(number: String): Boolean = try {
        PhoneNumberUtils.isEmergencyNumber(number)
    } catch (e: Exception) {
        Log.w("TelephonyController", "isEmergencyNumber failed", e)
        number.removePrefix("+") in setOf("911", "112", "999", "110", "119")
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
