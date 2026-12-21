package com.skyagent.app

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import android.util.Log
import com.skyagent.app.local.LocalLlmEngine
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
        AgentState.crashFileCleaner = {
            try {
                crashFile().delete()
            } catch (_: Throwable) {
            }
        }
        loadLastCrash()
        // v1.1.5: 네이티브 크래시(SIGSEGV/ABRT)나 LOW_MEMORY 로 직전에 꺼졌고 로드 breadcrumb 이 남아 있으면
        // '최근 오류' 카드에 원인을 표시한다. (네이티브 크래시는 Java 예외 핸들러가 못 잡는다)
        checkPreviousNativeExit()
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
     * v1.1.5: 모델 로드 직전에 남긴 breadcrumb(`last_load_breadcrumb.txt`)과
     * `ActivityManager.getHistoricalProcessExitReasons()`(API 30+)을 대조해
     * 직전 종료가 SIGNALED(SEGV/ABRT 등) 또는 LOW_MEMORY 였으면 원인을 '최근 오류' 카드에 남긴다.
     */
    private fun checkPreviousNativeExit() {
        try {
            val crumb = LocalLlmEngine.breadcrumbFile(this)
            if (!crumb.exists()) return
            val lines = try {
                crumb.readText().lines()
            } catch (_: Throwable) {
                emptyList()
            }
            val crumbAt = lines.firstOrNull()?.trim()?.toLongOrNull() ?: 0L
            val detail = lines.drop(1).joinToString(" ").trim().ifBlank { "모델 로드 중" }
            // breadcrumb 은 한 번 평가한 뒤 지운다. (성공 로드 때마다 다시 쓰고 지우므로, 남아 있으면 중단된 로드)
            try {
                crumb.delete()
            } catch (_: Throwable) {
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val am = getSystemService(ActivityManager::class.java) ?: return
            val exits = try {
                am.getHistoricalProcessExitReasons(packageName, 0, 8)
            } catch (_: Throwable) {
                emptyList()
            }
            val relevant = exits.firstOrNull { info ->
                info.timestamp == 0L || crumbAt == 0L || info.timestamp >= crumbAt - 5_000L
            } ?: return
            val summary: String? = when (relevant.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY ->
                    "직전 종료: 메모리 부족(LOW_MEMORY) — 시스템이 앱을 종료했어요.\n당시: $detail"
                ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_CRASH_NATIVE -> {
                    val sig = signalLabel(relevant.status)
                    val nativeCrash = relevant.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        relevant.status in NATIVE_SIGNALS
                    if (nativeCrash) {
                        "직전 종료: 네이티브 크래시 ${sig} — 모델 로드 중 앱이 강제 종료됐어요.\n당시: $detail"
                    } else {
                        null
                    }
                }
                else -> null
            }
            if (summary != null) {
                val desc = relevant.description?.trim().orEmpty()
                val extra = if (desc.isNotEmpty()) "\n시스템 설명: ${desc.take(160)}" else ""
                AgentState.recordErrorMessage("로컬 모델 네이티브 종료", summary + extra)
            }
        } catch (_: Throwable) {
        }
    }

    private fun signalLabel(signal: Int): String = when (signal) {
        4 -> "SIGILL(4)"
        5 -> "SIGTRAP(5)"
        6 -> "SIGABRT(6)"
        7 -> "SIGBUS(7)"
        8 -> "SIGFPE(8)"
        11 -> "SIGSEGV(11)"
        else -> "시그널 $signal"
    }

    /**
     * v1.0.4: 앱이 치명적 예외로 죽기 직전에 원인을 파일과 AgentState에 남긴다.
     * (메인 화면의 '최근 오류'에 표시되어 다음 제보 때 바로 원인을 알 수 있다.)
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                AgentState.recordCrash("치명적 오류", throwable)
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

        /** v1.1.5: 네이티브 크래시로 볼 시그널 번호 (SIGILL·SIGTRAP·SIGABRT·SIGBUS·SIGFPE·SIGSEGV) */
        private val NATIVE_SIGNALS = setOf(4, 5, 6, 7, 8, 11)

        lateinit var instance: SkyAgentApp
            private set
    }
}
