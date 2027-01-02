package com.dsha.whalepet

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View

/**
 * 编辑态灰色蒙版：只在目标卡片位置挖一个圆角洞，让目标卡片保持高亮。
 * 洞的位置由外部随滚动/键盘变化实时更新（view 本地坐标）。
 */
class EditDimView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val holeRect = RectF()
    private val holePath = Path()
    private var hasHole = false
    private var holeRadius = 0f

    /** 设置高亮洞（本地坐标）与圆角半径。 */
    fun setHole(left: Float, top: Float, right: Float, bottom: Float, radius: Float) {
        if (right <= left || bottom <= top) {
            clearHole()
            return
        }
        holeRect.set(left, top, right, bottom)
        holeRadius = radius
        hasHole = true
        invalidate()
    }

    fun clearHole() {
        hasHole = false
        invalidate()
    }

    /**
     * 洞内触摸穿透给下层（卡片内的编辑层、取消/保存按钮需要可点）；
     * 洞外消费触摸，阻止点到其它内容。
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (hasHole && holeRect.contains(event.x, event.y)) return false
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasHole) {
            canvas.drawColor(DIM_COLOR)
            return
        }
        holePath.reset()
        holePath.addRoundRect(holeRect, holeRadius, holeRadius, Path.Direction.CW)
        canvas.save()
        canvas.clipOutPath(holePath)   // API 26+
        canvas.drawColor(DIM_COLOR)
        canvas.restore()
    }

    companion object {
        /** 60% 黑：与系统对话框调暗接近 */
        private const val DIM_COLOR = 0x99000000.toInt()
    }
}
