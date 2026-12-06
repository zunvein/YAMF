package com.mja.reyamf.manager.window

/**
 * Geometry rules for the window chrome, kept free of Android types so they can be reasoned
 * about (and cross-checked) without a device.
 */
object WindowGeometry {

    /** Largest overhang the margin slider can ask for, in dp. */
    const val OVERHANG_MAX_DP = 16

    const val CORNER_NONE = -1
    const val CORNER_TOP_LEFT = 0
    const val CORNER_TOP_RIGHT = 1
    const val CORNER_BOTTOM_LEFT = 2
    const val CORNER_BOTTOM_RIGHT = 3

    // What dropping the window in a corner does. 0 keeps that corner's default.
    const val ACTION_DEFAULT = 0
    const val ACTION_SMALL = 1
    const val ACTION_FULLSCREEN = 2
    const val ACTION_MINIMIZE = 3
    const val ACTION_BACKGROUND = 4
    const val ACTION_PIN = 5
    const val ACTION_KEYBOARD = 6
    const val ACTION_COLLAPSE = 7
    const val ACTION_CLOSE = 8
    const val ACTION_NONE = 9

    /**
     * Corner the finger is pointing at, or [CORNER_NONE]. The zone is a square at each screen
     * corner, capped at a third of the screen so the four zones can never overlap.
     *
     * The finger decides on purpose: judging by the window's own clamp range made the test
     * always true for a window as large as the screen (both "top" and "bottom" were flush at
     * once), so every drag that reached an edge shrank the window.
     */
    fun cornerTarget(fingerX: Float, fingerY: Float, screenW: Int, screenH: Int, zonePx: Int): Int {
        if (screenW <= 0 || screenH <= 0 || zonePx <= 0) return CORNER_NONE
        val zoneX = zonePx.coerceAtMost(screenW / 3)
        val zoneY = zonePx.coerceAtMost(screenH / 3)
        val left = fingerX <= zoneX
        val right = fingerX >= screenW - zoneX
        val top = fingerY <= zoneY
        val bottom = fingerY >= screenH - zoneY
        return when {
            left && top -> CORNER_TOP_LEFT
            right && top -> CORNER_TOP_RIGHT
            left && bottom -> CORNER_BOTTOM_LEFT
            right && bottom -> CORNER_BOTTOM_RIGHT
            else -> CORNER_NONE
        }
    }

    /**
     * Action for a corner drop. Top corners shrink to Small (the original gesture); bottom
     * corners take the app fullscreen, since the bottom zones kept arming by accident.
     */
    fun cornerAction(configured: Int, corner: Int): Int {
        if (configured != ACTION_DEFAULT) return configured
        return if (corner == CORNER_BOTTOM_LEFT || corner == CORNER_BOTTOM_RIGHT) {
            ACTION_FULLSCREEN
        } else {
            ACTION_SMALL
        }
    }

    /** Window offset (gravity CENTER) that puts it flush on the corner's side. */
    fun cornerOffsetX(corner: Int, halfRange: Int): Int =
        if (corner == CORNER_TOP_RIGHT || corner == CORNER_BOTTOM_RIGHT) halfRange else -halfRange

    fun cornerOffsetY(corner: Int, halfRange: Int): Int =
        if (corner == CORNER_BOTTOM_LEFT || corner == CORNER_BOTTOM_RIGHT) halfRange else -halfRange

    /**
     * Edge pill bar size in dp. A negative margin is an overhang: the bar is pushed past the
     * screen edge and the window surface clips it, so only `thickness - overhang` stays visible.
     */
    fun pillBar(
        pillWidthDp: Int,
        thicknessDp: Float,
        marginDp: Int,
        overhangDp: Int
    ): PillBar {
        val margin = marginDp.coerceIn(0, (pillWidthDp - 2).coerceAtLeast(0))
        val overhang = overhangDp.coerceIn(0, OVERHANG_MAX_DP)
        val thickness = thicknessDp.coerceIn(1f, (pillWidthDp - margin).coerceAtLeast(1).toFloat())
        return PillBar(marginDp = margin, overhangDp = overhang, thicknessDp = thickness)
    }

    data class PillBar(val marginDp: Int, val overhangDp: Int, val thicknessDp: Float)

    /** Vertical offset (px) of the dock panel, clamped so it never leaves the screen. */
    fun dockOffsetY(screenH: Int, panelH: Int, anchorPx: Int, shiftPx: Int): Int =
        (anchorPx + shiftPx).coerceIn(0, (screenH - panelH).coerceAtLeast(0))
}
