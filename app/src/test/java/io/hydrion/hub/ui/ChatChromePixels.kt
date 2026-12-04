package io.hydrion.hub.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.ui.unit.IntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import kotlin.math.abs

internal fun assertTwoPixelChatRim(frame: Bitmap, bounds: IntRect, name: String, rim: Int, fill: Int) {
    fun pixel(dy: Int) = frame.getPixel(bounds.center.x, bounds.top + dy)
    assertEquals("$name second pixel", rim, pixel(1))
    if (bounds.width != bounds.height) {
        assertEquals("$name first pixel", rim, pixel(0))
        assertEquals("$name fill at third pixel", fill, pixel(2))
        return
    }
    // At the very top of a circle, Skia antialiases both sides of the curved stroke.
    fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
    assertTrue("$name first pixel is on the rim", distance(pixel(0), rim) < distance(pixel(0), fill))
    assertTrue("$name third pixel is inside the rim", distance(pixel(2), fill) < distance(pixel(2), rim))
    assertEquals("$name solid fill", fill, pixel(3))
}
