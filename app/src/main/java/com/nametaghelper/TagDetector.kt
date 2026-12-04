package com.nametaghelper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Det(val box: RectF, val conf: Float)

/**
 * Runs the trained name-tag model (YOLOv8 exported to TFLite).
 * Reads input size and output layout from the model itself, so a 1024x576 or 1280x736 export both work.
 */
class TagDetector(context: Context, assetName: String = "nametag.tflite") {
    private val modelBuf: ByteBuffer
    private var interpreter: Interpreter
    private var gpuDelegate: GpuDelegate? = null

    var usingGpu = false
        private set

    val inW: Int
    val inH: Int
    private val nchw: Boolean
    private val inBuf: ByteBuffer
    private val outBuf: ByteBuffer
    private val outC: Int
    private val outN: Int
    private val channelsFirst: Boolean
    private val pixels: IntArray
    private val inBmp: Bitmap
    private val canvas: Canvas
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    init {
        val bytes = context.assets.open(assetName).use { it.readBytes() }
        modelBuf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder())
        modelBuf.put(bytes)
        modelBuf.rewind()

        interpreter = createInterpreter(true)

        val ish = interpreter.getInputTensor(0).shape()      // [1, 3, H, W] or [1, H, W, 3]
        nchw = ish[1] == 3 && ish[3] != 3
        inH = if (nchw) ish[2] else ish[1]
        inW = if (nchw) ish[3] else ish[2]
        val osh = interpreter.getOutputTensor(0).shape()     // [1, 5, N] or [1, N, 5]
        channelsFirst = osh[1] < osh[2]
        outC = if (channelsFirst) osh[1] else osh[2]
        outN = if (channelsFirst) osh[2] else osh[1]

        inBuf = ByteBuffer.allocateDirect(4 * inW * inH * 3).order(ByteOrder.nativeOrder())
        outBuf = ByteBuffer.allocateDirect(4 * outC * outN).order(ByteOrder.nativeOrder())
        pixels = IntArray(inW * inH)
        inBmp = Bitmap.createBitmap(inW, inH, Bitmap.Config.ARGB_8888)
        canvas = Canvas(inBmp)

        // warm-up run; if the GPU path fails, fall back to CPU
        try {
            inBuf.rewind(); outBuf.rewind()
            interpreter.run(inBuf, outBuf)
        } catch (t: Throwable) {
            if (usingGpu) {
                interpreter.close()
                interpreter = createInterpreter(false)
                inBuf.rewind(); outBuf.rewind()
                interpreter.run(inBuf, outBuf)
            } else throw t
        }
    }

    private fun createInterpreter(tryGpu: Boolean): Interpreter {
        modelBuf.rewind()
        gpuDelegate?.close()
        gpuDelegate = null
        usingGpu = false
        val opts = Interpreter.Options()
        if (tryGpu) {
            try {
                val compat = CompatibilityList()
                try {
                    if (compat.isDelegateSupportedOnThisDevice) {
                        val d = GpuDelegate(compat.bestOptionsForThisDevice)
                        opts.addDelegate(d)
                        gpuDelegate = d
                        usingGpu = true
                    }
                } finally {
                    compat.close()
                }
            } catch (t: Throwable) {
                gpuDelegate = null
                usingGpu = false
            }
        }
        if (!usingGpu) opts.setNumThreads(Cfg.THREADS)
        return Interpreter(modelBuf, opts)
    }

    private fun at(a: FloatArray, c: Int, i: Int): Float =
        if (channelsFirst) a[c * outN + i] else a[i * outC + c]

    /** Finds tags in the top-left [sw] x [sh] part of [src]. Boxes are returned in that pixel space. */
    fun detect(src: Bitmap, sw: Int, sh: Int, minConf: Float): List<Det> {
        val scale = minOf(inW.toFloat() / sw, inH.toFloat() / sh)
        val nw = sw * scale
        val nh = sh * scale
        val padX = (inW - nw) / 2f
        val padY = (inH - nh) / 2f

        canvas.drawColor(Color.rgb(114, 114, 114))
        canvas.drawBitmap(src, Rect(0, 0, sw, sh), RectF(padX, padY, padX + nw, padY + nh), paint)
        inBmp.getPixels(pixels, 0, inW, 0, 0, inW, inH)

        inBuf.rewind()
        val fb = inBuf.asFloatBuffer()
        if (nchw) {
            val n = inW * inH
            for (i in 0 until n) {
                val p = pixels[i]
                fb.put(i, ((p shr 16) and 255) / 255f)
                fb.put(n + i, ((p shr 8) and 255) / 255f)
                fb.put(2 * n + i, (p and 255) / 255f)
            }
        } else {
            for (p in pixels) {
                fb.put(((p shr 16) and 255) / 255f)
                fb.put(((p shr 8) and 255) / 255f)
                fb.put((p and 255) / 255f)
            }
        }
        inBuf.rewind()
        outBuf.rewind()
        try {
            interpreter.run(inBuf, outBuf)
        } catch (t: Throwable) {
            if (!usingGpu) throw t
            interpreter.close()
            interpreter = createInterpreter(false)
            inBuf.rewind(); outBuf.rewind()
            interpreter.run(inBuf, outBuf)
        }
        outBuf.rewind()
        val arr = FloatArray(outC * outN)
        outBuf.asFloatBuffer().get(arr)

        val cands = ArrayList<Det>()
        for (i in 0 until outN) {
            var conf = 0f
            for (c in 4 until outC) {
                val v = at(arr, c, i)
                if (v > conf) conf = v
            }
            if (conf < minConf) continue
            var cx = at(arr, 0, i)
            var cy = at(arr, 1, i)
            var w = at(arr, 2, i)
            var h = at(arr, 3, i)
            // TFLite exports from Ultralytics give 0..1 coordinates; handle pixel coordinates too
            if (maxOf(maxOf(cx, cy), maxOf(w, h)) <= 2f) {
                cx *= inW; w *= inW; cy *= inH; h *= inH
            }
            val x1 = ((cx - w / 2f) - padX) / scale
            val y1 = ((cy - h / 2f) - padY) / scale
            val x2 = ((cx + w / 2f) - padX) / scale
            val y2 = ((cy + h / 2f) - padY) / scale
            val box = RectF(
                x1.coerceIn(0f, sw.toFloat()), y1.coerceIn(0f, sh.toFloat()),
                x2.coerceIn(0f, sw.toFloat()), y2.coerceIn(0f, sh.toFloat())
            )
            if (box.width() < 4f || box.height() < 4f) continue
            cands.add(Det(box, conf))
        }
        return nms(cands, 0.45f)
    }

    private fun nms(list: List<Det>, thr: Float): List<Det> {
        val sorted = list.sortedByDescending { it.conf }
        val keep = ArrayList<Det>()
        for (d in sorted) {
            var ok = true
            for (k in keep) if (iou(d.box, k.box) > thr) { ok = false; break }
            if (ok) keep.add(d)
        }
        return keep
    }

    fun close() {
        try { interpreter.close() } catch (t: Throwable) {}
        try { gpuDelegate?.close() } catch (t: Throwable) {}
    }
}
