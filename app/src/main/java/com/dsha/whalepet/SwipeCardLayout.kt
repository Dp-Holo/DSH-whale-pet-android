package com.dsha.whalepet

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs

/**
 * 卡片横向滑动容器（跟随手指）：
 * - 左滑 → 删除（阈值 56dp）、右滑 → 编辑（阈值 72dp，更严）；
 * - 横向占优 1.8 倍才进入"跟手"状态，卡片（MaterialCardView 父视图）随手指水平移动（限幅 120dp）；
 * - 松手：达到阈值 → 回弹 + 触发回调；未达阈值 → 回弹不触发；
 * - 纵向手势交给外层 ScrollView；点击/双击/图标点击不受影响（未进入跟手时不拦截）。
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
    var maxTranslationDp: Float = 120f
    /** 当前是否允许滑动（编辑/删除确认进行中返回 false） */
    var canSwipe: () -> Boolean = { true }

    private val density = resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val card: View? get() = parent as? View
    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var dragging = false

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // 用屏幕 raw 坐标：卡片（父视图）在移动，局部坐标会跟着变，产生反馈抖动
                downX = ev.rawX
                downY = ev.rawY
                dragging = false
                tracking = canSwipe()
                // 手指在卡片上按下时先禁止外层 ScrollView 拦截，等方向明确：
                // 横向 → 一直锁住；纵向 → 立即释放，让列表正常滚动。
                if (tracking) parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return false
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                val adx = abs(dx)
                val ady = abs(dy)
                if (!dragging) {
                    // 纵向优先：释放锁定并交给 ScrollView
                    if (ady > adx && ady > touchSlop) {
                        tracking = false
                        parent?.requestDisallowInterceptTouchEvent(false)
                        return false
                    }
                    // 横向占优且超过 touchSlop：拦截并开始跟手
                    if (adx > touchSlop && adx > ady * 1.8f) {
                        dragging = true
                        return true
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                tracking = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return false
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!dragging) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downX
                val max = maxTranslationDp * density
                card?.translationX = dx.coerceIn(-max, max)
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = event.rawX - downX
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                finishSwipe(dx)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                parent?.requestDisallowInterceptTouchEvent(false)
                springBack()
                return true
            }
        }
        return true
    }

    private fun finishSwipe(dx: Float) {
        val adx = abs(dx)
        val threshold = (if (dx < 0) leftThresholdDp else rightThresholdDp) * density
        val triggered = adx >= threshold
        // 先回弹（卡片回到原位），再走标准流程
        springBack()
        if (triggered) {
            if (dx < 0) listener?.onSwipeLeft() else listener?.onSwipeRight()
        }
    }

    private fun springBack() {
        val c = card ?: return
        c.animate().cancel()
        c.animate()
            .translationX(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }
}
