package com.family.home.ui

import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.Toast
import com.family.home.R

/** 悬浮条：短按回首页，长按进入家属设置。 */
class SettingsHoldGesture(
    private val view: View,
    private val onTap: () -> Unit,
    private val onHold: () -> Unit
) : View.OnTouchListener, View.OnAttachStateChangeListener {
    private val handler = Handler(Looper.getMainLooper())
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var fired = false
    private var hinted = false
    private var hint: Toast? = null
    private val hintTask = Runnable {
        if (tracking) {
            hinted = true
            hint = Toast.makeText(view.context, R.string.bar_hold_hint, Toast.LENGTH_SHORT)
            hint?.show()
        }
    }
    private val holdTask = Runnable {
        if (tracking) {
            fired = true
            hint?.cancel()
            onHold()
        }
    }

    init {
        view.setOnClickListener { onTap() }
        view.setOnTouchListener(this)
        view.addOnAttachStateChangeListener(this)
    }

    override fun onTouch(v: View, event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                tracking = true
                fired = false
                hinted = false
                downX = event.x
                downY = event.y
                v.isPressed = true
                handler.postDelayed(hintTask, 2_500L)
                handler.postDelayed(holdTask, 5_000L)
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(event.x - downX) > slop ||
                    kotlin.math.abs(event.y - downY) > slop) cancel()
            }
            MotionEvent.ACTION_UP -> {
                val tap = tracking && !fired && !hinted
                cancel()
                if (tap) v.performClick()
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> cancel()
        }
        return true
    }

    fun cancel() {
        tracking = false
        view.isPressed = false
        handler.removeCallbacks(hintTask)
        handler.removeCallbacks(holdTask)
        hint?.cancel()
        hint = null
    }

    override fun onViewDetachedFromWindow(v: View) = cancel()
    override fun onViewAttachedToWindow(v: View) {}
}
