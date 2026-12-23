package com.boldreminders.bold_reminders

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The full-screen ringing screen. Shown over the lock screen by the alarm
 * notification's full-screen intent. One big Dismiss button.
 */
class AlarmActivity : Activity() {

    private val closer: () -> Unit = { runOnUiThread { finishAndRemoveTask() } }
    private val redraw: () -> Unit = {
        runOnUiThread { AlarmService.current?.let { setContentView(buildView(it)) } }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val ringing = AlarmService.current
        if (ringing == null) {
            finishAndRemoveTask()
            return
        }
        setContentView(buildView(ringing))
    }

    override fun onResume() {
        super.onResume()
        AlarmService.onStopped = closer
        AlarmService.onChanged = redraw
        if (AlarmService.current == null) finishAndRemoveTask()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        AlarmService.current?.let { setContentView(buildView(it)) }
    }

    override fun onDestroy() {
        if (AlarmService.onStopped === closer) AlarmService.onStopped = null
        if (AlarmService.onChanged === redraw) AlarmService.onChanged = null
        super.onDestroy()
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun buildView(r: AlarmService.Ringing): LinearLayout {
        // Wrap-up alarms (5 minutes before Deep work ends) are deep teal so they
        // can't be mistaken for an event alarm (near-black with a yellow button).
        val wrap = r.wrapTitles.isNotEmpty()
        val bg = if (wrap) "#0B4F4A" else "#111317"
        val accent = if (wrap) "#7FE3D4" else "#FFD54F"
        val buttonText = if (wrap) "#06302C" else "#111317"
        val muted = if (wrap) "#B7D9D5" else "#9AA0A6"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(bg))
            setPadding(dp(32f), dp(48f), dp(32f), dp(48f))
        }

        if (wrap) {
            root.addView(TextView(this).apply {
                text = "WRAP UP"
                setTextColor(Color.parseColor(accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
                letterSpacing = 0.08f
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(24f))
            })
        }

        root.addView(TextView(this).apply {
            text = AlarmStore.timeText(r.at)
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 72f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            gravity = Gravity.CENTER
        })

        r.wrapTitles.forEach { t ->
            root.addView(TextView(this).apply {
                text = t
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                gravity = Gravity.CENTER
                setPadding(0, dp(12f), 0, 0)
            })
        }
        if (wrap && r.wrapEnd > 0) {
            root.addView(TextView(this).apply {
                val left = ((r.wrapEnd - System.currentTimeMillis() + 59_999L) / 60_000L).coerceAtLeast(1L)
                text = "Ends at ${AlarmStore.timeText(r.wrapEnd)}, in $left minute${if (left == 1L) "" else "s"}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                gravity = Gravity.CENTER
                setPadding(0, dp(8f), 0, 0)
            })
        }

        if (wrap && r.titles.isNotEmpty()) {
            // An event alarm rang at the same time: list it under the wrap-up.
            root.addView(TextView(this).apply {
                text = "Also starting now"
                setTextColor(Color.parseColor(accent))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(0, dp(24f), 0, 0)
            })
        }
        r.titles.forEach { t ->
            root.addView(TextView(this).apply {
                text = t
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, if (wrap) 22f else 28f)
                gravity = Gravity.CENTER
                setPadding(0, dp(12f), 0, 0)
            })
        }

        root.addView(TextView(this).apply {
            text = "Bold Reminders"
            setTextColor(Color.parseColor(muted))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            setPadding(0, dp(16f), 0, dp(56f))
        })

        val dismiss = Button(this).apply {
            text = "Dismiss"
            isAllCaps = false
            setTextColor(Color.parseColor(buttonText))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(40f).toFloat()
                setColor(Color.parseColor(accent))
            }
            setOnClickListener {
                startService(
                    Intent(this@AlarmActivity, AlarmService::class.java)
                        .setAction(AlarmService.ACTION_DISMISS)
                )
                finishAndRemoveTask()
            }
        }
        root.addView(dismiss, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(80f)))
        return root
    }
}
