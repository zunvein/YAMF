package com.mja.reyamf

import com.mja.reyamf.common.model.WindowOrientation
import org.junit.Assert.assertEquals
import org.junit.Test

class WindowOrientationTest {

    @Test
    fun `fixed landscape activities lock landscape`() {
        // ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE / SENSOR_LANDSCAPE / REVERSE_LANDSCAPE /
        // USER_LANDSCAPE.
        listOf(0, 6, 8, 11).forEach { value ->
            assertEquals("screenOrientation=$value", WindowOrientation.LANDSCAPE, WindowOrientation.lockForScreenOrientation(value))
        }
    }

    @Test
    fun `fixed portrait activities lock portrait`() {
        // PORTRAIT / SENSOR_PORTRAIT / REVERSE_PORTRAIT / USER_PORTRAIT.
        listOf(1, 7, 9, 12).forEach { value ->
            assertEquals("screenOrientation=$value", WindowOrientation.PORTRAIT, WindowOrientation.lockForScreenOrientation(value))
        }
    }

    @Test
    fun `sensor and unspecified activities stay automatic`() {
        // UNSPECIFIED / USER / SENSOR / FULL_SENSOR / FULL_USER.
        listOf(-1, 2, 4, 10, 13).forEach { value ->
            assertEquals("screenOrientation=$value", WindowOrientation.AUTO, WindowOrientation.lockForScreenOrientation(value))
        }
    }

    @Test
    fun `locked activities are pinned without a shape`() {
        assertEquals(WindowOrientation.LOCKED, WindowOrientation.lockForScreenOrientation(14))
        assertEquals(1, WindowOrientation.shapeFor(WindowOrientation.LOCKED, phoneLandscape = true))
        assertEquals(0, WindowOrientation.shapeFor(WindowOrientation.LOCKED, phoneLandscape = false))
    }

    @Test
    fun `requested orientation maps to a target shape`() {
        listOf(0, 6, 8, 11).forEach { assertEquals(1, WindowOrientation.shapeForRequest(it)) }
        listOf(1, 7, 9, 12).forEach { assertEquals(0, WindowOrientation.shapeForRequest(it)) }
        listOf(-1, 2, 4, 10, 13, 14).forEach { assertEquals(-1, WindowOrientation.shapeForRequest(it)) }
    }

    @Test
    fun `shape follows the lock and falls back to the phone`() {
        assertEquals(1, WindowOrientation.shapeFor(WindowOrientation.LANDSCAPE, phoneLandscape = false))
        assertEquals(0, WindowOrientation.shapeFor(WindowOrientation.PORTRAIT, phoneLandscape = true))
        assertEquals(1, WindowOrientation.shapeFor(WindowOrientation.AUTO, phoneLandscape = true))
        assertEquals(0, WindowOrientation.shapeFor(WindowOrientation.AUTO, phoneLandscape = false))
    }

    @Test
    fun `rotate targets the opposite of the window shape, not the phone rotation`() {
        // This phone's landscape slot is 210x400: a landscape phone opens a portrait-shaped
        // window. The first Rotate must target landscape; keying it off the phone rotation made
        // it reshape to portrait again (same shape, re-centred, other dpi) and only the second
        // tap actually rotated the window.
        assertEquals(0, WindowOrientation.shapeOf(210f, 400f))
        assertEquals(1, WindowOrientation.oppositeShape(210f, 400f))
        assertEquals(1, WindowOrientation.shapeOf(400f, 210f))
        assertEquals(0, WindowOrientation.oppositeShape(400f, 210f))
        // A square counts as portrait, so Rotate always changes the aspect ratio.
        assertEquals(0, WindowOrientation.shapeOf(300f, 300f))
        assertEquals(1, WindowOrientation.oppositeShape(300f, 300f))
    }

    @Test
    fun `fit keeps the aspect ratio when the screen is narrower`() {
        // 600x360 landscape on a 400dp-wide portrait screen.
        val (w, h) = WindowOrientation.fitInto(600f, 360f, maxWidth = 400f, maxHeight = 800f)
        assertEquals(400f, w, 0.01f)
        assertEquals(240f, h, 0.01f)
    }

    @Test
    fun `fit keeps the aspect ratio when the screen is shorter`() {
        // 600x360 landscape on a 300dp-tall landscape screen.
        val (w, h) = WindowOrientation.fitInto(600f, 360f, maxWidth = 800f, maxHeight = 300f)
        assertEquals(500f, w, 0.01f)
        assertEquals(300f, h, 0.01f)
    }

    @Test
    fun `fit leaves a size that already fits untouched`() {
        val (w, h) = WindowOrientation.fitInto(280f, 380f, maxWidth = 400f, maxHeight = 800f)
        assertEquals(280f, w, 0.01f)
        assertEquals(380f, h, 0.01f)
    }

    @Test
    fun `fit ignores a broken size instead of dividing by zero`() {
        val (w, h) = WindowOrientation.fitInto(0f, 0f, maxWidth = 400f, maxHeight = 800f)
        assertEquals(0f, w, 0.01f)
        assertEquals(0f, h, 0.01f)
    }
}
