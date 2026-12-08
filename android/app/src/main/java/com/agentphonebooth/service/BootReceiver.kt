package com.agentphonebooth.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.agentphonebooth.security.BridgeDesiredState
import com.agentphonebooth.security.SecureTokenStore

/** Starts the bridge after reboot when a phone credential is already saved. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (
            action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        if (!BridgeDesiredState.isRunning(context)) return
        if (SecureTokenStore.load(context).isBlank()) return
        try {
            BridgeService.start(context, persistIntent = false)
        } catch (_: SecurityException) {
            // Foreground-start restrictions are recoverable; the next app resume retries.
        }
    }
}
