package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.skyagent.app.DialogTurn
import kotlin.math.abs

/**
 * SYSTEM_ALERT_WINDOW 오버레이.
 *  - 다른 앱 위에서도 상태(연결/듣는 중/실행 중)와 실시간 자막(내 말 · AI 답변)을 보여 준다.
 *  - 마이크 음소거(🎤/🔇), 자막 접기/펼치기(자막▾), 즉시 중지(⏹).
 *  - 초기 위치는 화면 상단/중앙 버튼을 가리지 않도록 하단 안전 구역에 두고 드래그로 옮길 수 있다.
 *  - 제스처(탭·스와이프) 실행 중에는 FLAG_NOT_TOUCHABLE로 터치를 통과시켜 오버레이가
 *    대상 앱의 버튼을 가로막지 않게 한다.
 */
class OverlayController(
    private val context: Context,
    private val onToggleMute: () -> Unit,
    private val onStop: () -> Unit
) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var root: LinearLayout? = null
    private var dot: View? = null
    private var statusText: TextView? = null
    private var muteButton: TextView? = null
    private var subtitleToggle: TextView? = null
    private var subtitleContainer: LinearLayout? = null
    private var prevUserLine: TextView? = null
    private var prevAgentLine: TextView? = null
    private var userLine: TextView? = null
    private var agentLine: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var muted: Boolean = false

    @Volatile
    private var touchThrough: Boolean = false
    private var subtitlesCollapsed: Boolean = false
    private var turnsSnapshot: List<DialogTurn> = emptyList()

    fun canDraw(): Boolean = Settings.canDrawOverlays(context)

    fun show() {
        mainHandler.post {
            if (root != null) return@post
            if (!canDraw()) {
                Log.w(TAG, "Overlay permission not granted")
                return@post
            }
            val maxTextWidth = (context.resources.displayMetrics.widthPixels - dp(40)).coerceAtLeast(dp(180))

            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(20).toFloat()
                    setColor(Color.parseColor("#CC0B1220"))
                    setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
            }

            // ---- 헤더: 상태 점 + 상태 텍스트 + 음소거 + 자막 접기 + 중지
            val header = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val d = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#22C55E"))
                }
            }
            header.addView(d, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })

            val label = TextView(context).apply {
                text = "연결 중…"
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(160)
            }
            header.addView(label, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

            val toggle = TextView(context).apply {
                text = "자막▾"
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 11f
                setPadding(dp(8), dp(4), dp(8), dp(4))
                setOnClickListener {
                    subtitlesCollapsed = !subtitlesCollapsed
                    renderSubtitles()
                }
            }
            header.addView(toggle)

            val mute = TextView(context).apply {
                text = "🎤"
                textSize = 16f
                setPadding(dp(8), dp(2), dp(8), dp(2))
                setOnClickListener {
                    muted = !muted
                    updateMuteIcon()
                    onToggleMute()
                }
            }
            header.addView(mute)

            val stop = TextView(context).apply {
                text = "⏹"
                textSize = 16f
                setTextColor(Color.WHITE)
                setPadding(dp(8), dp(2), dp(6), dp(2))
                setOnClickListener { onStop() }
            }
            header.addView(stop)

            container.addView(header)

            // ---- 자막 박스: 직전 턴(흐리게) + 현재 턴(내 말 / AI 답변)
            val subtitle = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(2), dp(4), dp(2), dp(2))
            }

            val prevUser = makeSubtitleLine(
                color = 0xFF94A3B8.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
            val prevAgent = makeSubtitleLine(
                color = 0xFF94A3B8.toInt(),
                sizeSp = 11f,
                maxLines = 1,
                maxWidthPx = maxTextWidth
            )
            val user = makeSubtitleLine(
                color = 0xFF93C5FD.toInt(),
                sizeSp = 12f,
                maxLines = 2,
                maxWidthPx = maxTextWidth
            )
            val agent = makeSubtitleLine(
                color = 0xFFF8FAFC.toInt(),
                sizeSp = 13f,
                maxLines = 3,
                maxWidthPx = maxTextWidth
            )
            subtitle.addView(prevUser)
            subtitle.addView(prevAgent)
            subtitle.addView(user)
            subtitle.addView(agent)
            container.addView(subtitle)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    (if (touchThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
                PixelFormat.TRANSLUCENT
            ).apply {
                // 초기 위치: 화면 하단(내비게이션 바 위) 안전 구역 → 상단/중앙 버튼을 가리지 않는다.
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                x = 0
                y = dp(76)
            }

            container.setOnTouchListener(object : View.OnTouchListener {
                private var initialX = 0
                private var initialY = 0
                private var initialTouchX = 0f
                private var initialTouchY = 0f
                private var moved = false

                override fun onTouch(v: View, event: MotionEvent): Boolean {
                    if (touchThrough) return false
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            initialX = lp.x
                            initialY = lp.y
                            initialTouchX = event.rawX
                            initialTouchY = event.rawY
                            moved = false
                            return true
                        }

                        MotionEvent.ACTION_MOVE -> {
                            val dx = (event.rawX - initialTouchX).toInt()
                            val dy = (event.rawY - initialTouchY).toInt()
                            if (abs(dx) > dp(6) || abs(dy) > dp(6)) moved = true
                            if (moved) {
                                lp.x = initialX + dx
                                lp.y = initialY + dy
                                try {
                                    wm.updateViewLayout(container, lp)
                                } catch (_: Throwable) {
                                }
                            }
                            return true
                        }

                        MotionEvent.ACTION_UP -> {
                            if (!moved) v.performClick()
                            return true
                        }
                    }
                    return false
                }
            })

            try {
                wm.addView(container, lp)
                root = container
                dot = d
                statusText = label
                muteButton = mute
                subtitleToggle = toggle
                subtitleContainer = subtitle
                prevUserLine = prevUser
                prevAgentLine = prevAgent
                userLine = user
                agentLine = agent
                params = lp
                updateMuteIcon()
                renderSubtitles()
            } catch (t: Throwable) {
                Log.e(TAG, "addView failed", t)
            }
        }
    }

    private fun makeSubtitleLine(
        color: Int,
        sizeSp: Float,
        maxLines: Int,
        maxWidthPx: Int
    ): TextView = TextView(context).apply {
        setTextColor(color)
        textSize = sizeSp
        this.maxLines = maxLines
        ellipsize = TextUtils.TruncateAt.END
        maxWidth = maxWidthPx
        setLineSpacing(0f, 1.05f)
        visibility = View.GONE
    }

    fun updateStatus(text: String, colorHex: String) {
        mainHandler.post {
            statusText?.text = text
            try {
                (dot?.background as? GradientDrawable)?.setColor(Color.parseColor(colorHex))
            } catch (_: Throwable) {
            }
        }
    }

    /** 대화 턴 목록이 바뀔 때마다 호출: 최신 턴(+직전 턴)을 자막 박스에 반영한다. */
    fun updateTranscript(turns: List<DialogTurn>) {
        turnsSnapshot = turns
        mainHandler.post { renderSubtitles() }
    }

    private fun renderSubtitles() {
        val box = subtitleContainer ?: return
        val toggle = subtitleToggle
        toggle?.text = if (subtitlesCollapsed) "자막▸" else "자막▾"

        val current = turnsSnapshot.lastOrNull()
        val previous = turnsSnapshot.dropLast(1).lastOrNull()

        val curUser = current?.userText?.trim().orEmpty()
        val curAgent = current?.agentText?.trim().orEmpty()
        val prevUser = previous?.userText?.trim().orEmpty()
        val prevAgent = previous?.agentText?.trim().orEmpty()

        val showPrev = !subtitlesCollapsed && (prevUser.isNotEmpty() || prevAgent.isNotEmpty())
        val showCur = !subtitlesCollapsed && (curUser.isNotEmpty() || curAgent.isNotEmpty())

        prevUserLine?.apply {
            text = if (showPrev && prevUser.isNotEmpty()) "나: ${tailTrim(prevUser, 80)}" else ""
            visibility = if (showPrev && prevUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        prevAgentLine?.apply {
            text = if (showPrev && prevAgent.isNotEmpty()) "AI: ${tailTrim(prevAgent, 80)}" else ""
            visibility = if (showPrev && prevAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }
        userLine?.apply {
            text = if (showCur && curUser.isNotEmpty()) "나: ${tailTrim(curUser, 140)}" else ""
            visibility = if (showCur && curUser.isNotEmpty()) View.VISIBLE else View.GONE
        }
        agentLine?.apply {
            text = if (showCur && curAgent.isNotEmpty()) "AI: ${tailTrim(curAgent, 260)}" else ""
            visibility = if (showCur && curAgent.isNotEmpty()) View.VISIBLE else View.GONE
        }

        val anyVisible = showPrev || showCur
        box.visibility = if (anyVisible) View.VISIBLE else View.GONE
    }

    /** 자막이 길어지면 최신 부분이 보이도록 뒤쪽 maxChars만 남긴다. */
    private fun tailTrim(text: String, maxChars: Int): String {
        return if (text.length <= maxChars) text else "…" + text.takeLast(maxChars)
    }

    fun setMuted(value: Boolean) {
        muted = value
        mainHandler.post { updateMuteIcon() }
    }

    private fun updateMuteIcon() {
        muteButton?.text = if (muted) "🔇" else "🎤"
    }

    /**
     * 제스처 직전/중에 오버레이가 터치를 가로채지 않도록 FLAG_NOT_TOUCHABLE을 토글한다.
     * 화면에는 그대로 보이면서 터치만 아래 앱으로 통과된다.
     */
    fun setTouchThrough(enabled: Boolean) {
        touchThrough = enabled
        mainHandler.post {
            val view = root ?: return@post
            val lp = params ?: return@post
            val newFlags = if (enabled) {
                lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            } else {
                lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            }
            if (newFlags != lp.flags) {
                lp.flags = newFlags
                try {
                    wm.updateViewLayout(view, lp)
                } catch (t: Throwable) {
                    Log.w(TAG, "updateViewLayout(touchThrough=$enabled) failed", t)
                }
            }
        }
    }

    fun hide() {
        mainHandler.post {
            val view = root ?: return@post
            root = null
            dot = null
            statusText = null
            muteButton = null
            subtitleToggle = null
            subtitleContainer = null
            prevUserLine = null
            prevAgentLine = null
            userLine = null
            agentLine = null
            params = null
            turnsSnapshot = emptyList()
            touchThrough = false
            subtitlesCollapsed = false
            try {
                wm.removeView(view)
            } catch (_: Throwable) {
            }
        }
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "SkyOverlay"
    }
}
