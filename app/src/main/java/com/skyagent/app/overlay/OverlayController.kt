package com.skyagent.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * SYSTEM_ALERT_WINDOW 오버레이: 다른 앱 위에서도 상태(연결/듣는 중/실행 중)를 보여 주고
 * 마이크 음소거와 즉시 중지를 할 수 있는 플로팅 컨트롤.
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
    private var params: WindowManager.LayoutParams? = null
    private var muted: Boolean = false

    fun canDraw(): Boolean = Settings.canDrawOverlays(context)

    fun show() {
        mainHandler.post {
            if (root != null) return@post
            if (!canDraw()) {
                Log.w(TAG, "Overlay permission not granted")
                return@post
            }
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(Color.parseColor("#CC111827"))
                    setStroke(dp(1), Color.parseColor("#55FFFFFF"))
                }
            }

            val d = View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#22C55E"))
                }
            }
            container.addView(d, LinearLayout.LayoutParams(dp(10), dp(10)).apply { marginEnd = dp(8) })

            val label = TextView(context).apply {
                text = "연결 중…"
                setTextColor(Color.WHITE)
                textSize = 12f
                maxLines = 1
            }
            container.addView(label)

            val mute = TextView(context).apply {
                text = "🎤"
                textSize = 16f
                setPadding(dp(10), dp(2), dp(10), dp(2))
                setOnClickListener {
                    muted = !muted
                    updateMuteIcon()
                    onToggleMute()
                }
            }
            container.addView(mute)

            val stop = TextView(context).apply {
                text = "⏹"
                textSize = 16f
                setPadding(dp(8), dp(2), dp(6), dp(2))
                setOnClickListener { onStop() }
            }
            container.addView(stop)

            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(120)
            }

            container.setOnTouchListener(object : View.OnTouchListener {
                private var initialX = 0
                private var initialY = 0
                private var initialTouchX = 0f
                private var initialTouchY = 0f
                private var moved = false

                override fun onTouch(v: View, event: MotionEvent): Boolean {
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
                params = lp
                updateMuteIcon()
            } catch (t: Throwable) {
                Log.e(TAG, "addView failed", t)
            }
        }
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

    fun setMuted(value: Boolean) {
        muted = value
        mainHandler.post { updateMuteIcon() }
    }

    private fun updateMuteIcon() {
        muteButton?.text = if (muted) "🔇" else "🎤"
    }

    fun hide() {
        mainHandler.post {
            val view = root ?: return@post
            root = null
            dot = null
            statusText = null
            muteButton = null
            params = null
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
