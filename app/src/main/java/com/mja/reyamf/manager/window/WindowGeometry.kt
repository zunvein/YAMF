package com.mja.reyamf.manager.window

/**
 * Geometry rules for the window chrome, kept free of Android types so they can be reasoned
 * about (and cross-checked) without a device.
 */
object WindowGeometry {

    const val CORNER_NONE = -1
    const val CORNER_TOP_LEFT = 0
    const val CORNER_TOP_RIGHT = 1
    const val CORNER_BOTTOM_LEFT = 2
    const val CORNER_BOTTOM_RIGHT = 3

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

    /** Window offset (gravity CENTER) that puts it flush on the corner's side. */
    fun cornerOffsetX(corner: Int, halfRange: Int): Int =
        if (corner == CORNER_TOP_RIGHT || corner == CORNER_BOTTOM_RIGHT) halfRange else -halfRange

    fun cornerOffsetY(corner: Int, halfRange: Int): Int =
        if (corner == CORNER_BOTTOM_LEFT || corner == CORNER_BOTTOM_RIGHT) halfRange else -halfRange

    /** Edge pill bar size in dp, clamped so the bar always fits inside the pill's touch box. */
    fun pillBar(pillWidthDp: Int, thicknessDp: Float, marginDp: Int): PillBar {
        val margin = marginDp.coerceIn(0, (pillWidthDp - 2).coerceAtLeast(0))
        val thickness = thicknessDp.coerceIn(1f, (pillWidthDp - margin).coerceAtLeast(1).toFloat())
        return PillBar(marginDp = margin, thicknessDp = thickness)
    }

    data class PillBar(val marginDp: Int, val thicknessDp: Float)

    /** Vertical offset (px) of the dock panel, clamped so it never leaves the screen. */
    fun dockOffsetY(screenH: Int, panelH: Int, anchorPx: Int, shiftPx: Int): Int =
        (anchorPx + shiftPx).coerceIn(0, (screenH - panelH).coerceAtLeast(0))
}
