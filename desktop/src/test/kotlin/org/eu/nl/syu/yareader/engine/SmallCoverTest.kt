/*
 * Ruina - An open-source ebook reader
 * Copyright (C) 2026 Ruina Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package org.eu.nl.syu.yareader.engine

import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.math.abs
import org.eu.nl.syu.yareader.image.CoverSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [ReaderEngineProvider.shrinkCover] of the engine in use. */
class SmallCoverTest {

    private fun picture(width: Int, height: Int, format: String = "jpg", type: Int = BufferedImage.TYPE_INT_RGB): ByteArray {
        val image = BufferedImage(width, height, type)
        image.createGraphics().run {
            paint = GradientPaint(0f, 0f, Color(200, 40, 30), 0f, height.toFloat(), Color(20, 60, 180))
            fillRect(0, 0, width, height)
            dispose()
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()
    }

    private fun shrink(data: ByteArray) = TestEngine.run { ReaderEngines.active.shrinkCover(data, CoverSize.MIN_DIMENSION, CoverSize.JPEG_QUALITY) }

    private fun sizeAfter(width: Int, height: Int) = ImageIO.read(shrink(picture(width, height))!!.inputStream()).run { this.width to this.height }

    @Test
    fun `big covers get smaller, others keep their size`() {
        assertEquals(1000 to 1500, sizeAfter(1600, 2400))
        assertEquals(1500 to 750, sizeAfter(6000, 3000))
        assertEquals(1600 to 1600, sizeAfter(1600, 1600))
        assertEquals(333 to 777, sizeAfter(333, 777))
        assertEquals(1 to 1, sizeAfter(1, 1))
    }

    @Test
    fun `the colours stay`() {
        for (type in listOf(BufferedImage.TYPE_INT_RGB, BufferedImage.TYPE_BYTE_GRAY)) {
            val data = picture(1600, 2400, type = type)
            val before = ImageIO.read(data.inputStream())
            val after = ImageIO.read(shrink(data)!!.inputStream())
            for (share in listOf(.1, .5, .9)) {
                val a = Color(before.getRGB(800, (2400 * share).toInt()))
                val b = Color(after.getRGB(500, (1500 * share).toInt()))
                assertTrue("$a, $b", listOf(a.red - b.red, a.green - b.green, a.blue - b.blue).all { abs(it) < 6 })
            }
        }
    }

    @Test
    fun `what isn't a whole JPEG is left to the system`() {
        val data = picture(1600, 2400)
        assertNotNull(shrink(data))
        assertNull(shrink(data.copyOf(data.size / 2)))
        assertNull(shrink(data.copyOf(300)))
        assertNull(shrink(picture(100, 100, "png")))
        assertNull(shrink(ByteArray(0)))
        assertNull(shrink(ByteArray(1000) { it.toByte() }))
    }
}
