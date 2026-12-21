package com.skyagent.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.skyagent.app.i18n.L
import com.skyagent.app.service.PendingProjectionHolder
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.service.WakeWordService
import com.skyagent.app.settings.SecureSettings

/**
 * v1.1.7: 호출 이름(웨이크 워드)로 시작할 때 앱 화면(MainActivity)을 열지 않고
 * 이 투명 액티비티에서 화면 공유(MediaProjection) 시스템 동의 팝업만 띄운다.
 *
 *  - 매니페스트: Theme.Translucent.NoTitleBar · noHistory · excludeFromRecents · taskAffinity=""
 *  - 동의하면 결과 토큰을 PendingProjectionHolder 에 보관하고 SkyForegroundService 를 바로 시작한다.
 *  - 동의/취소 어느 쪽이든 애니메이션 없이 즉시 finish() 해서 원래 보던 앱 화면이 그대로 유지된다.
 *  - 취소했고 호출 이름 대기가 켜져 있으면 WakeWordService 가 다시 조용히 듣기 시작한다.
 */
class ScreenShareConsentActivity : ComponentActivity() {

    private var launched = false

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            PendingProjectionHolder.offer(result.resultCode, data)
            val initialText = intent.getStringExtra(EXTRA_INITIAL_TEXT).orEmpty()
            val fromWakeWord = intent.getBooleanExtra(EXTRA_WAKE_WORD, true)
            val start = Intent(this, SkyForegroundService::class.java)
                .setAction(SkyForegroundService.ACTION_START)
                .putExtra(SkyForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SkyForegroundService.EXTRA_PROJECTION_DATA, data)
            if (initialText.isNotBlank()) {
                start.putExtra(SkyForegroundService.EXTRA_INITIAL_TEXT, initialText)
            }
            if (fromWakeWord) {
                start.putExtra(SkyForegroundService.EXTRA_WAKE_WORD, true)
            }
            try {
                ContextCompat.startForegroundService(this, start)
            } catch (t: Throwable) {
                Log.e(TAG, "failed to start agent after consent", t)
                AgentState.recordErrorMessage(
                    L.t("화면 공유", "Screen share"),
                    L.t(
                        "에이전트를 시작하지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                        "Couldn't start the agent: ${t.message ?: t.javaClass.simpleName}"
                    )
                )
            }
        } else {
            // 동의를 취소 — 호출 이름 대기가 켜져 있으면 다시 조용히 듣는다. (앱 화면은 열지 않음)
            try {
                if (SecureSettings(this).wakeWordEnabled &&
                    SkyForegroundService.instance?.isSessionRunning != true
                ) {
                    WakeWordService.start(this)
                }
            } catch (_: Throwable) {
            }
        }
        finishWithoutAnimation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null || launched) return
        launched = true
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpm.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        } catch (t: Throwable) {
            Log.e(TAG, "screen capture consent launch failed", t)
            AgentState.recordErrorMessage(
                L.t("화면 공유", "Screen share"),
                L.t(
                    "화면 공유 동의 창을 띄우지 못했어요: ${t.message ?: t.javaClass.simpleName}",
                    "Couldn't open the screen sharing consent dialog: ${t.message ?: t.javaClass.simpleName}"
                )
            )
            finishWithoutAnimation()
        }
    }

    private fun finishWithoutAnimation() {
        try {
            finish()
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "ScreenShareConsent"
        const val EXTRA_INITIAL_TEXT = "initial_text"
        const val EXTRA_WAKE_WORD = "wake_word"
    }
}
