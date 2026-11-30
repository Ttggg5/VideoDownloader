package com.vdbrowser.app

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Wraps a full-screen video. Vertical drags on the left half change the
 * brightness and on the right half the volume; double-tapping the left or
 * right third skips 10 s. Every touch it doesn't use reaches the player.
 */
class VideoGestureLayer(
    context: Context,
    private val window: Window,
    private val onSeek: (seconds: Int) -> Unit
) : FrameLayout(context) {

    private enum class Mode { UNDECIDED, PASS, BRIGHTNESS, VOLUME }

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private var mode = Mode.PASS
    private var downX = 0f
    private var downY = 0f
    private var startValue = 0f

    private val pill = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 16f
        val padH = (20 * density).toInt()
        val padV = (10 * density).toInt()
        setPadding(padH, padV, padH, padV)
        background = GradientDrawable().apply {
            cornerRadius = 24 * density
            setColor(0xB3000000.toInt())
        }
        visibility = GONE
        elevation = 8 * density
    }
    private val hidePill = Runnable { pill.visibility = GONE }

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val third = width / 3f
            when {
                e.x < third -> { onSeek(-10); flash(context.getString(R.string.seek_back)) }
                e.x > width - third -> { onSeek(10); flash(context.getString(R.string.seek_forward)) }
            }
            return true
        }
    })

    init {
        setBackgroundColor(Color.BLACK)
    }

    /** Put the pill on top once the video view has been added. */
    fun attachPill() {
        (pill.parent as? android.view.ViewGroup)?.removeView(pill)
        addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER))
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        detector.onTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                // Leave the screen edges to Android's own gestures.
                val edge = 48 * density
                mode = if (ev.y < edge || ev.y > height - edge) Mode.PASS else Mode.UNDECIDED
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (mode == Mode.UNDECIDED) mode = Mode.PASS
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.UNDECIDED) {
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (dy > slop * 2 && dy > dx * 1.5f) {
                        mode = if (downX < width / 2f) Mode.BRIGHTNESS else Mode.VOLUME
                        startValue = if (mode == Mode.BRIGHTNESS) currentBrightness() else currentVolume()
                        cancelChildren(ev)
                    } else if (dx > slop * 2) {
                        mode = Mode.PASS
                    }
                }
                if (mode == Mode.BRIGHTNESS || mode == Mode.VOLUME) {
                    adjust((downY - ev.y) / (height * 0.8f))
                    return true
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val adjusting = mode == Mode.BRIGHTNESS || mode == Mode.VOLUME
                mode = Mode.PASS
                if (adjusting) {
                    pill.removeCallbacks(hidePill)
                    pill.postDelayed(hidePill, 600)
                    return true
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    /** Restore the system brightness when leaving full screen. */
    fun reset() {
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    private fun cancelChildren(ev: MotionEvent) {
        val cancel = MotionEvent.obtain(ev)
        cancel.action = MotionEvent.ACTION_CANCEL
        super.dispatchTouchEvent(cancel)
        cancel.recycle()
    }

    private fun adjust(delta: Float) {
        val value = (startValue + delta).coerceIn(0f, 1f)
        val percent = (value * 100).roundToInt()
        if (mode == Mode.BRIGHTNESS) {
            val lp = window.attributes
            lp.screenBrightness = value.coerceAtLeast(0.01f)
            window.attributes = lp
            show(context.getString(R.string.brightness_value, percent))
        } else {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, (value * max).roundToInt(), 0) }
            show(context.getString(R.string.volume_value, percent))
        }
    }

    private fun currentBrightness(): Float {
        val set = window.attributes.screenBrightness
        if (set >= 0f) return set
        val sys = runCatching {
            Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return sys / 255f
    }

    private fun currentVolume(): Float {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun show(text: String) {
        pill.removeCallbacks(hidePill)
        pill.text = text
        pill.visibility = VISIBLE
        pill.bringToFront()
    }

    private fun flash(text: String) {
        show(text)
        pill.postDelayed(hidePill, 700)
    }
}
