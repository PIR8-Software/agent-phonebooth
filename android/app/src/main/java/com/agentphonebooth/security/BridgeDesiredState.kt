package com.agentphonebooth.security

import android.content.Context

/** Persisted user intent; deliberately separate from the encrypted credential. */
object BridgeDesiredState {
    private const val PREFS_NAME = "agent_phonebooth_runtime"
    private const val PREF_DESIRED_RUNNING = "desired_running"

    fun isRunning(context: Context): Boolean = context
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        .getBoolean(PREF_DESIRED_RUNNING, false)

    fun setRunning(context: Context, running: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_DESIRED_RUNNING, running)
            .commit()
    }
}
