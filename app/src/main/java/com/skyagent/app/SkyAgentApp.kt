package com.skyagent.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class SkyAgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                "Sky Agent 실행 상태",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Sky Agent가 화면 공유와 마이크를 사용하는 동안 표시되는 알림"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    companion object {
        const val NOTIF_CHANNEL_ID = "sky_agent_channel"
        const val NOTIF_ID = 1001

        lateinit var instance: SkyAgentApp
            private set
    }
}
