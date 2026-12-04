package com.nametaghelper

import android.graphics.RectF

fun iou(a: RectF, b: RectF): Float {
    val l = maxOf(a.left, b.left)
    val t = maxOf(a.top, b.top)
    val r = minOf(a.right, b.right)
    val bt = minOf(a.bottom, b.bottom)
    val iw = r - l
    val ih = bt - t
    if (iw <= 0f || ih <= 0f) return 0f
    val inter = iw * ih
    val union = a.width() * a.height() + b.width() * b.height() - inter
    return if (union <= 0f) 0f else inter / union
}
