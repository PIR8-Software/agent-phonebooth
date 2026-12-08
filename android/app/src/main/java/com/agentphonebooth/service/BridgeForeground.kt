package com.agentphonebooth.service

import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build

object BridgeForeground {
    const val TYPES =
        ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

    fun start(service: Service, notificationId: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            service.startForeground(notificationId, notification, TYPES)
        } else {
            service.startForeground(notificationId, notification)
        }
    }
}
