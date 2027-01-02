package com.dsha.whalepet

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 卡片横向滑动容器：只"观察"触摸（onInterceptTouchEvent），不干扰子视图的点击/双击/滚动。
 *
 * - 左滑 → 删除（阈值较松，leftThresholdDp，默认 56）
 * - 右滑 → 编辑（阈值更严，rightThresholdDp，默认 72，误触代价大）
 * - 纵向位移明显大于横向时放弃本次手势，交给外层 ScrollView 滚动
 * - 触发后吞掉本次触摸的剩余事件，避免松手时误触子视图（点击/双击）
 */
class SwipeCardLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    interface OnSwipeListener {
        fun onSwipeLeft()
        fun onSwipeRight()
    }

    var listener: OnSwipeListener? = null
    var leftThresholdDp: Float = 56f
    var rightThresholdDp: Float = 72f

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var swallowUntilUp = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (swallowUntilUp) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                swallowUntilUp = false
            }
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                tracking = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                val dx = ev.x - downX
                val dy = ev.y - downY
                val adx = abs(dx)
                val ady = abs(dy)
                // 纵向优先：明显是竖向手势 → 放弃，交给 ScrollView
                if (ady > adx && ady > touchSlop) {
                    tracking = false
                    return false
                }
                // 必须横向占优（1.8 倍）且达到阈值
                if (adx > ady * 1.8f) {
                    val threshold = (if (dx < 0) leftThresholdDp else rightThresholdDp) * density
                    if (adx >= threshold) {
                        tracking = false
                        swallowUntilUp = true
                        if (dx < 0) listener?.onSwipeLeft() else listener?.onSwipeRight()
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracking = false
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (swallowUntilUp) {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                swallowUntilUp = false
            }
            return true
        }
        return super.onTouchEvent(event)
    }
}
