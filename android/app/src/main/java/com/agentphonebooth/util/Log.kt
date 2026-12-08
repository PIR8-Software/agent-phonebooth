package com.agentphonebooth.util

import android.util.Log as AndroidLog
import com.agentphonebooth.BuildConfig

/** Debug-gated logcat wrapper. Release builds stay silent. */
object Log {
    fun d(tag: String, msg: String) {
        if (BuildConfig.DEBUG) AndroidLog.d(tag, msg)
    }

    fun i(tag: String, msg: String) {
        if (BuildConfig.DEBUG) AndroidLog.i(tag, msg)
    }

    fun w(tag: String, msg: String) {
        if (BuildConfig.DEBUG) AndroidLog.w(tag, msg)
    }

    fun w(tag: String, msg: String, tr: Throwable) {
        if (BuildConfig.DEBUG) AndroidLog.w(tag, msg, tr)
    }

    fun e(tag: String, msg: String) {
        if (BuildConfig.DEBUG) AndroidLog.e(tag, msg)
    }

    fun e(tag: String, msg: String, tr: Throwable) {
        if (BuildConfig.DEBUG) AndroidLog.e(tag, msg, tr)
    }

    fun v(tag: String, msg: String) {
        if (BuildConfig.DEBUG) AndroidLog.v(tag, msg)
    }
}
