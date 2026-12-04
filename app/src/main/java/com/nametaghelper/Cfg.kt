package com.nametaghelper

/** Tuning constants. Change these if there are too many / too few boxes. */
object Cfg {
    // ---- which detections are believed ----
    /** Minimum confidence (0..1) for a box in a normal part of the screen. Raise it for fewer wrong boxes. */
    const val BASE_CONF = 0.60f

    /** Stricter confidence inside game HUD areas (hotbar, bars, buttons, top bar), where wrong boxes mostly appear. */
    const val STRICT_CONF = 0.80f

    /** A new box must be found in this many detections in a row before it is shown... */
    const val CONFIRM_HITS = 2

    /** ...unless the model is this sure straight away. */
    const val CONFIRM_CONF = 0.85f

    /** Name tags are wide and short. Boxes with a shape outside this range are ignored. */
    const val MIN_ASPECT = 1.6f
    const val MAX_ASPECT = 9.0f

    /** Smallest box (in captured-image pixels) that can be a tag. */
    const val MIN_W = 20f
    const val MIN_H = 8f

    // ---- speed ----
    /** Long side (pixels) of the captured screen image. Smaller = faster, but far tags get harder to see. */
    const val CAPTURE_LONG_SIDE = 1024

    /** Pause (ms) after a detection before the next one starts. */
    const val MIN_DETECT_GAP_MS = 30L

    /** After each detection the detector rests for (time it took) x this, so the game keeps CPU. 0 = never rest. */
    const val REST_FACTOR = 1.0f

    /** CPU threads for the model. Fewer threads = more CPU left for the game. */
    const val THREADS = 2

    // ---- frame-by-frame tracking between detections ----
    /** How far (in half-resolution pixels) a tag may move between two frames and still be followed. */
    const val TRACK_RADIUS = 14

    /** How far to search when a finished detection is matched to the current picture (covers detector delay). */
    const val RELOCATE_RADIUS = 40

    /** Average pixel difference (0..255) above which a tag is considered "not found" in a frame. */
    const val MAX_MATCH_COST = 60f

    /** The remembered picture of a tag is refreshed when the match is better than this. */
    const val REFRESH_COST = 30f

    /** Frames in a row a tag may fail to match before it is dropped. */
    const val MAX_BAD_FRAMES = 8

    /** A confirmed box survives this many detections in which the model did not see it. */
    const val PERSIST_CYCLES = 3

    /** Confidence needed at the centre of a box (cx, cy as fractions of the screen). */
    fun needConf(cx: Float, cy: Float): Float {
        val hud =
            (cx in 0.20f..0.80f && cy > 0.74f) ||    // hotbar + health + hunger bars
            (cx < 0.26f && cy > 0.55f) ||            // FPS text + movement pad (bottom-left)
            (cx > 0.84f && cy in 0.25f..0.85f) ||    // action buttons (right side)
            (cy < 0.09f)                             // top bar (teams, menu buttons)
        return if (hud) STRICT_CONF else BASE_CONF
    }
}
