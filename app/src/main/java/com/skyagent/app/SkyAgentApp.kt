package com.skyagent.app

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.util.Log
import com.skyagent.app.guard.GuardrailPolicy
import com.skyagent.app.i18n.L
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SkyAgentApp : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        L.init(this)
        // v1.2.0: 안전 가드레일 설정(가드레일 토글·민감 앱 보호 목록) 캐시 초기화
        try {
            GuardrailPolicy.reload(this)
        } catch (_: Throwable) {
        }
        val nm = getSystemService(NotificationManager::class.java)
        if (nm != null && nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIF_CHANNEL_ID,
                L.t("Sky Agent 실행 상태", "Sky Agent status"),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = L.t(
                    "Sky Agent가 화면 공유와 마이크를 사용하는 동안 표시되는 알림",
                    "Notification shown while Sky Agent uses screen sharing and the microphone"
                )
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
        AgentState.crashFileCleaner = {
            try {
                crashFile().delete()
            } catch (_: Throwable) {
            }
        }
        loadLastCrash()
        installCrashLogger()
    }

    private fun crashFile(): File = File(filesDir, "last_crash.txt")

    private fun loadLastCrash() {
        try {
            val f = crashFile()
            if (f.exists()) {
                val text = f.readText().trim()
                if (text.isNotEmpty()) AgentState.lastCrash.value = text
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * v1.0.4: 앱이 치명적 예외로 죽기 직전에 원인을 파일과 AgentState에 남긴다.
     * (메인 화면의 '최근 오류'에 표시되어 다음 제보 때 바로 원인을 알 수 있다.)
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                AgentState.recordCrash(L.t("치명적 오류", "Fatal error"), throwable)
                val stamp = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA).format(Date())
                val text = buildString {
                    append(stamp).append('\n')
                    append(throwable.javaClass.name).append(": ").append(throwable.message ?: "").append('\n')
                    append(
                        throwable.stackTraceToString()
                            .lineSequence().take(30).joinToString("\n")
                    )
                }
                crashFile().writeText(text)
                Log.e(TAG, "Uncaught exception on ${thread.name}", throwable)
            } catch (_: Throwable) {
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    companion object {
        private const val TAG = "SkyAgentApp"
        const val NOTIF_CHANNEL_ID = "sky_agent_channel"
        const val NOTIF_ID = 1001

        lateinit var instance: SkyAgentApp
            private set
    }
}
