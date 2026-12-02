package com.lmcamera.app

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.core.widget.NestedScrollView

/** 内容自适应高度、但不超过 [maxHeight] 的滚动容器（展开面板限高 65% 屏高用） */
class MaxHeightNestedScrollView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : NestedScrollView(context, attrs) {

    var maxHeight: Int = 0

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val hm = if (maxHeight > 0) {
            ViewGroup.getChildMeasureSpec(
                heightMeasureSpec, paddingBottom + paddingTop, maxHeight
            ).let {
                android.view.View.MeasureSpec.makeMeasureSpec(maxHeight, android.view.View.MeasureSpec.AT_MOST)
            }
        } else heightMeasureSpec
        super.onMeasure(widthMeasureSpec, hm)
    }
}
