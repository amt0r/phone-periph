package com.phoneperiph.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.phoneperiph.data.LogBuffer
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Optional Stage 4 overlay prompt (`SYSTEM_ALERT_WINDOW`). When enabled, displays a compact top
 * banner over any foreground app (such as YouTube) when a PC-initiated feature requires consent,
 * and also attempts a guarded foreground launch while the overlay window is attached.
 */
@Singleton
class OverlayActionPromptController @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val logBuffer: LogBuffer,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var attachedView: View? = null

    private val autoDismissRunnable = Runnable {
        dismissInternal("timeout")
    }

    fun canDrawOverlays(): Boolean = Settings.canDrawOverlays(context)

    fun show(action: ConsolidatedActionNotification) {
        if (!canDrawOverlays()) return
        mainHandler.post {
            showOnMain(action)
        }
    }

    fun dismiss() {
        mainHandler.post {
            dismissInternal("cleared")
        }
    }

    private fun showOnMain(action: ConsolidatedActionNotification) {
        if (!canDrawOverlays()) return
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        dismissInternal("replace")

        val cardBg = GradientDrawable().apply {
            setColor(Color.parseColor("#F21A1D24"))
            cornerRadius = dp(22f).toFloat()
            setStroke(dp(1f), Color.parseColor("#3D94A3B8"))
        }

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardBg
            setPadding(dp(16f), dp(12f), dp(12f), dp(12f))
            elevation = dp(10f).toFloat()
        }

        val textColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8f)
            }
        }

        val titleView = TextView(context).apply {
            text = action.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val bodyView = TextView(context).apply {
            text = action.text
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        textColumn.addView(titleView)
        textColumn.addView(bodyView)

        val allowButton = Button(context).apply {
            text = action.buttonLabel
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0D7A84"))
                cornerRadius = dp(18f).toFloat()
            }
            setPadding(dp(14f), dp(8f), dp(14f), dp(8f))
            minHeight = 0
            minimumHeight = 0
            setOnClickListener {
                val tapIntent = QuickStartActivity.createResolveActionsIntent(
                    context = context,
                    needMic = action.needMicForeground || action.needPermission,
                    needPhoneAudio = action.needMediaProjection,
                    reason = "overlay_tap",
                )
                dismissInternal("overlay_tap")
                runCatching { context.startActivity(tapIntent) }
                    .onFailure { t -> logBuffer.w(TAG, "Overlay tap launch failed: ${t.message}") }
            }
        }

        val closeButton = TextView(context).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(10f), dp(6f), dp(8f), dp(6f))
            setOnClickListener {
                dismissInternal("user_dismiss")
            }
        }

        container.addView(textColumn)
        container.addView(allowButton)
        container.addView(closeButton)

        val params = WindowManager.LayoutParams(
            context.resources.displayMetrics.widthPixels - dp(24f),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(48f)
        }

        runCatching {
            wm.addView(container, params)
            attachedView = container
            mainHandler.postDelayed(autoDismissRunnable, AUTO_DISMISS_MS)
            logBuffer.i(TAG, "Displayed overlay action prompt (${action.buttonLabel})")

            container.post {
                val autoIntent = QuickStartActivity.createResolveActionsIntent(
                    context = context,
                    needMic = action.needMicForeground || action.needPermission,
                    needPhoneAudio = action.needMediaProjection,
                    reason = "overlay_auto",
                )
                runCatching {
                    context.startActivity(autoIntent)
                    logBuffer.i(TAG, "Attempted overlay_auto launch (${action.buttonLabel})")
                }.onFailure { t ->
                    logBuffer.w(TAG, "overlay_auto blocked (${t::class.java.simpleName}: ${t.message}); keeping 1-tap overlay")
                }
            }
        }.onFailure { t ->
            logBuffer.w(TAG, "Failed adding TYPE_APPLICATION_OVERLAY view: ${t::class.java.simpleName}: ${t.message}")
        }
    }

    private fun dismissInternal(reason: String) {
        mainHandler.removeCallbacks(autoDismissRunnable)
        val view = attachedView ?: return
        attachedView = null
        val wm = context.getSystemService(WindowManager::class.java)
        runCatching { wm?.removeViewImmediate(view) }
            .onFailure {
                runCatching { wm?.removeView(view) }
            }
        logBuffer.d(TAG, "Dismissed overlay action prompt (reason=$reason)")
    }

    private fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    companion object {
        private const val TAG = "OverlayPrompt"
        private const val AUTO_DISMISS_MS = 20_000L
    }
}
