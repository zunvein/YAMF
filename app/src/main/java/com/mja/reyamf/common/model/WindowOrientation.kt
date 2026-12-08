package com.mja.reyamf.common.model

/**
 * Shape of a floating window, independent of the phone's rotation.
 *
 * A game that only runs landscape used to get a portrait-shaped VirtualDisplay, so the app
 * drew its landscape layout rotated inside the portrait surface. The window now pins its
 * shape to the app's declared orientation, and the Rotate menu item pins it by hand.
 */
object WindowOrientation {
    /** Follow the phone's rotation (the shipped behaviour). */
    const val AUTO = 0

    /** Content is wider than tall. */
    const val LANDSCAPE = 1

    /** Content is taller than wide. */
    const val PORTRAIT = 2

    /**
     * The app locks to the orientation it launched in (SCREEN_ORIENTATION_LOCKED). Follow the
     * phone at creation, but do not offer Rotate: the app will keep its launch orientation.
     */
    const val LOCKED = 3

    // ActivityInfo.SCREEN_ORIENTATION_* values, duplicated so the JVM unit tests do not need
    // an android.jar on the classpath. Anything that can follow the sensor stays AUTO.
    private const val ORIENTATION_LANDSCAPE = 0
    private const val ORIENTATION_PORTRAIT = 1
    private const val ORIENTATION_SENSOR_LANDSCAPE = 6
    private const val ORIENTATION_SENSOR_PORTRAIT = 7
    private const val ORIENTATION_REVERSE_LANDSCAPE = 8
    private const val ORIENTATION_REVERSE_PORTRAIT = 9
    private const val ORIENTATION_USER_LANDSCAPE = 11
    private const val ORIENTATION_USER_PORTRAIT = 12
    private const val ORIENTATION_LOCKED = 14

    /**
     * Lock implied by an activity's `android:screenOrientation`. `unspecified`, `sensor`,
     * `fullSensor` and `user` can follow the device, so they stay [AUTO].
     */
    fun lockForScreenOrientation(screenOrientation: Int): Int = when (screenOrientation) {
        ORIENTATION_LANDSCAPE,
        ORIENTATION_SENSOR_LANDSCAPE,
        ORIENTATION_REVERSE_LANDSCAPE,
        ORIENTATION_USER_LANDSCAPE -> LANDSCAPE

        ORIENTATION_PORTRAIT,
        ORIENTATION_SENSOR_PORTRAIT,
        ORIENTATION_REVERSE_PORTRAIT,
        ORIENTATION_USER_PORTRAIT -> PORTRAIT

        ORIENTATION_LOCKED -> LOCKED

        else -> AUTO
    }

    /** Shape (0 portrait, 1 landscape) a window opens with, given the lock and phone rotation. */
    fun shapeFor(lock: Int, phoneLandscape: Boolean): Int = when (lock) {
        LANDSCAPE -> 1
        PORTRAIT -> 0
        else -> if (phoneLandscape) 1 else 0
    }

    /** Shape (0 portrait, 1 landscape) of a window that is [width]x[height]. */
    fun shapeOf(width: Float, height: Float): Int = if (width > height) 1 else 0

    /**
     * Shape the Rotate menu item targets: the opposite of the window's own shape. It must not
     * be keyed off the phone rotation: this phone's landscape slot is 210x400 (portrait-shaped),
     * so in landscape the first Rotate used to reshape to portrait again — same shape, window
     * re-centred, app re-flowed at the other dpi — and only the second tap rotated it.
     */
    fun oppositeShape(width: Float, height: Float): Int = 1 - shapeOf(width, height)

    /** Shape an app's setRequestedOrientation asks for: 1 landscape, 0 portrait, -1 no reshape. */
    fun shapeForRequest(requestedOrientation: Int): Int = when (requestedOrientation) {
        ORIENTATION_LANDSCAPE,
        ORIENTATION_SENSOR_LANDSCAPE,
        ORIENTATION_REVERSE_LANDSCAPE,
        ORIENTATION_USER_LANDSCAPE -> 1

        ORIENTATION_PORTRAIT,
        ORIENTATION_SENSOR_PORTRAIT,
        ORIENTATION_REVERSE_PORTRAIT,
        ORIENTATION_USER_PORTRAIT -> 0

        else -> -1
    }

    /**
     * Scales [width]x[height] down until it fits [maxWidth]x[maxHeight], keeping the aspect
     * ratio. Clamping the two axes independently turns a 16:9 landscape window on a portrait
     * screen into a square, which is exactly the shape that makes a game look broken.
     */
    fun fitInto(width: Float, height: Float, maxWidth: Float, maxHeight: Float): Pair<Float, Float> {
        if (width <= 0f || height <= 0f || maxWidth <= 0f || maxHeight <= 0f) return width to height
        val scale = minOf(1f, maxWidth / width, maxHeight / height)
        return (width * scale) to (height * scale)
    }
}
