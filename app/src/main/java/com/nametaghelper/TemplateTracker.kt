package com.nametaghelper

import android.graphics.RectF
import java.nio.ByteBuffer
import kotlin.math.roundToInt

/** Pixel size of one tracking "unit" (the tracker works on a half-size grey picture). */
const val DS = 2

/** Read-only view of one captured RGBA frame. */
class FrameView(val buf: ByteBuffer, val rowStride: Int, val w: Int, val h: Int) {
    fun gray(x: Int, y: Int): Int {
        val i = y * rowStride + x * 4
        return (((buf.get(i).toInt() and 255) * 77) +
            ((buf.get(i + 1).toInt() and 255) * 150) +
            ((buf.get(i + 2).toInt() and 255) * 29)) shr 8
    }
}

/** Result of one finished detection plus the grey picture it was made from. */
class DetResult(val dets: List<Det>, val gray: ByteArray, val gw: Int, val gh: Int, val gen: Int)

class MatchResult(val dx: Int, val dy: Int, val cost: Float)

/** Grey crop in tracking units: sample (ux0+i, uy0+j) is taken at pixel ((ux0+i)*DS, (uy0+j)*DS). */
fun grayCrop(f: FrameView, ux0: Int, uy0: Int, uw: Int, uh: Int): ByteArray {
    val out = ByteArray(uw * uh)
    val maxX = f.w - 1
    val maxY = f.h - 1
    var k = 0
    for (j in 0 until uh) {
        val y = minOf(maxY, (uy0 + j) * DS)
        for (i in 0 until uw) {
            val x = minOf(maxX, (ux0 + i) * DS)
            out[k++] = f.gray(x, y).toByte()
        }
    }
    return out
}

private fun sad(win: ByteArray, ww: Int, t: ByteArray, tw: Int, th: Int, cx: Int, cy: Int, sub: Int, limit: Int): Int {
    var sum = 0
    var j = 0
    while (j < th) {
        val wi = (cy + j) * ww + cx
        val ti = j * tw
        var i = 0
        while (i < tw) {
            val d = (win[wi + i].toInt() and 255) - (t[ti + i].toInt() and 255)
            sum += if (d < 0) -d else d
            i += sub
        }
        if (sum >= limit) return sum
        j += sub
    }
    return sum
}

/**
 * Finds where picture [t] (tw x th units) is now, searching +-R units around (ux, uy).
 * Returns the shift in units and the average pixel difference, or null if the search area is outside the frame.
 */
fun matchTemplate(f: FrameView, t: ByteArray, tw: Int, th: Int, ux: Int, uy: Int, R: Int): MatchResult? {
    val maxU = f.w / DS
    val maxV = f.h / DS
    val wx0 = maxOf(0, ux - R)
    val wy0 = maxOf(0, uy - R)
    val wx1 = minOf(maxU, ux + tw + R)
    val wy1 = minOf(maxV, uy + th + R)
    val ww = wx1 - wx0
    val wh = wy1 - wy0
    if (ww < tw || wh < th) return null
    val win = grayCrop(f, wx0, wy0, ww, wh)

    val cxMin = maxOf(0, ux - R - wx0)
    val cxMax = minOf(ww - tw, ux + R - wx0)
    val cyMin = maxOf(0, uy - R - wy0)
    val cyMax = minOf(wh - th, uy + R - wy0)
    if (cxMax < cxMin || cyMax < cyMin) return null

    val sub = if (tw * th > 2500) 2 else 1
    var best = Int.MAX_VALUE
    var bx = -1
    var by = -1

    var cy = cyMin
    while (cy <= cyMax) {
        var cx = cxMin
        while (cx <= cxMax) {
            val s = sad(win, ww, t, tw, th, cx, cy, sub, best)
            if (s < best) { best = s; bx = cx; by = cy }
            cx += 2
        }
        cy += 2
    }
    if (bx < 0) return null

    val rx = bx
    val ry = by
    for (yy in maxOf(cyMin, ry - 1)..minOf(cyMax, ry + 1)) {
        for (xx in maxOf(cxMin, rx - 1)..minOf(cxMax, rx + 1)) {
            val s = sad(win, ww, t, tw, th, xx, yy, sub, best)
            if (s < best) { best = s; bx = xx; by = yy }
        }
    }
    val n = ((tw + sub - 1) / sub) * ((th + sub - 1) / sub)
    return MatchResult(bx + wx0 - ux, by + wy0 - uy, best.toFloat() / n)
}

/**
 * Follows every name tag frame by frame by looking for the tag's own pixels near where it was,
 * so boxes stay glued to tags while the (slower) model only adds, removes and corrects them.
 * Must only be used from one thread.
 */
class TemplateTracker {
    private class Track(val box: RectF, var conf: Float) {
        var hits = 1
        var misses = 0
        var bad = 0
        var confirmed = false
        var tmpl = ByteArray(0)
        var tw = 0
        var th = 0
    }

    private val tracks = ArrayList<Track>()

    fun clear() = tracks.clear()

    fun shown(): List<Shown> = tracks.filter { it.confirmed }.map { Shown(RectF(it.box), it.conf) }

    private fun grab(t: Track, f: FrameView) {
        val maxU = f.w / DS
        val maxV = f.h / DS
        val ux = (t.box.left / DS).toInt().coerceIn(0, maxU - 1)
        val uy = (t.box.top / DS).toInt().coerceIn(0, maxV - 1)
        val availW = maxU - ux
        val availH = maxV - uy
        if (availW < 6 || availH < 3) { t.tw = 0; return }
        val tw = (t.box.width() / DS).roundToInt().coerceIn(6, availW)
        val th = (t.box.height() / DS).roundToInt().coerceIn(3, availH)
        t.tmpl = grayCrop(f, ux, uy, tw, th)
        t.tw = tw
        t.th = th
    }

    /** Called for every captured frame: moves each box to where its tag is now. */
    fun step(f: FrameView) {
        val it = tracks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (t.tw == 0) { it.remove(); continue }
            val ux = (t.box.left / DS).toInt().coerceIn(0, f.w / DS - 1)
            val uy = (t.box.top / DS).toInt().coerceIn(0, f.h / DS - 1)
            val m = matchTemplate(f, t.tmpl, t.tw, t.th, ux, uy, Cfg.TRACK_RADIUS)
            if (m == null || m.cost > Cfg.MAX_MATCH_COST) {
                t.bad++
                if (t.bad > Cfg.MAX_BAD_FRAMES) it.remove()
                continue
            }
            t.bad = 0
            t.box.offset((m.dx * DS).toFloat(), (m.dy * DS).toFloat())
            if (m.cost < Cfg.REFRESH_COST) grab(t, f)
        }
    }

    /** Called when the model has finished a detection (made from an older frame) - brings it up to date. */
    fun integrate(res: DetResult, f: FrameView) {
        if (res.gw != f.w / DS || res.gh != f.h / DS) return
        val used = BooleanArray(tracks.size)
        val fresh = ArrayList<Track>()

        for (d in res.dets) {
            val ux = (d.box.left / DS).toInt().coerceIn(0, res.gw - 1)
            val uy = (d.box.top / DS).toInt().coerceIn(0, res.gh - 1)
            val availW = res.gw - ux
            val availH = res.gh - uy
            if (availW < 6 || availH < 3) continue
            val tw = (d.box.width() / DS).roundToInt().coerceIn(6, availW)
            val th = (d.box.height() / DS).roundToInt().coerceIn(3, availH)

            // where is this tag in the CURRENT frame? (the detection is a bit old)
            val box = RectF(d.box)
            val tmpl = ByteArray(tw * th)
            for (j in 0 until th) {
                System.arraycopy(res.gray, (uy + j) * res.gw + ux, tmpl, j * tw, tw)
            }
            val m = matchTemplate(f, tmpl, tw, th, ux, uy, Cfg.RELOCATE_RADIUS)
            if (m != null && m.cost <= Cfg.MAX_MATCH_COST) {
                box.offset((m.dx * DS).toFloat(), (m.dy * DS).toFloat())
            }

            // same tag as one we already follow?
            var bi = -1
            var bv = 0.25f
            for (i in tracks.indices) {
                if (used[i]) continue
                val v = iou(tracks[i].box, box)
                if (v > bv) { bv = v; bi = i }
            }
            if (bi >= 0) {
                used[bi] = true
                val t = tracks[bi]
                val k = 0.6f
                t.box.set(
                    t.box.left + (box.left - t.box.left) * k,
                    t.box.top + (box.top - t.box.top) * k,
                    t.box.right + (box.right - t.box.right) * k,
                    t.box.bottom + (box.bottom - t.box.bottom) * k
                )
                t.conf = d.conf
                t.hits++
                t.misses = 0
                t.bad = 0
                if (t.hits >= Cfg.CONFIRM_HITS || d.conf >= Cfg.CONFIRM_CONF) t.confirmed = true
                grab(t, f)
            } else {
                val t = Track(box, d.conf)
                t.confirmed = d.conf >= Cfg.CONFIRM_CONF
                grab(t, f)
                if (t.tw > 0) fresh.add(t)
            }
        }

        // tags the model did not see this time
        val keep = ArrayList<Track>()
        for (i in tracks.indices) {
            val t = tracks[i]
            if (!used[i]) t.misses++
            val limit = if (t.confirmed) Cfg.PERSIST_CYCLES else 0
            if (t.misses <= limit) keep.add(t)
        }
        keep.addAll(fresh)

        // two boxes on the same tag: keep the better one
        val out = ArrayList<Track>()
        for (t in keep.sortedByDescending { it.hits }) {
            var dup = false
            for (o in out) if (iou(o.box, t.box) > 0.6f) { dup = true; break }
            if (!dup) out.add(t)
        }
        tracks.clear()
        tracks.addAll(out)
    }
}
