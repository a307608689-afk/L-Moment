package com.lmcamera.app

import android.content.Context
import android.util.AttributeSet
import android.widget.ImageView

/** 正方形 ImageView：高度恒等于宽度，供 RAW 相册网格使用。 */
class SquareImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : ImageView(context, attrs) {

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, widthMeasureSpec)
    }
}
