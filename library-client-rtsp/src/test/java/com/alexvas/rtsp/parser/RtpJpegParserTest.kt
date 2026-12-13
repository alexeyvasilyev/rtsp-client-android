package com.alexvas.rtsp.parser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO

class RtpJpegParserTest {

    private class Jpeg(val tables: ByteArray, val scan: ByteArray)

    /** Baseline 4:2:0 JPEG from ImageIO (standard Huffman tables), split into DQT tables and scan data. */
    private fun encode(image: BufferedImage): Pair<ByteArray, Jpeg> {
        val out = ByteArrayOutputStream()
        ImageIO.write(image, "jpg", out)
        val jpeg = out.toByteArray()
        val tables = ByteArrayOutputStream()
        var pos = 2
        while (true) {
            val marker = jpeg[pos + 1].toInt() and 0xFF
            val len = ((jpeg[pos + 2].toInt() and 0xFF) shl 8) or (jpeg[pos + 3].toInt() and 0xFF)
            if (marker == 0xDB) {
                // Possibly several tables in one DQT segment: Pq/Tq + 64 bytes each
                var p = pos + 4
                while (p < pos + 2 + len) { tables.write(jpeg, p + 1, 64); p += 65 }
            }
            pos += 2 + len
            if (marker == 0xDA) break
        }
        return jpeg to Jpeg(tables.toByteArray(), jpeg.copyOfRange(pos, jpeg.size))
    }

    private fun packets(jpeg: Jpeg, type: Int, q: Int, width: Int, height: Int, mtu: Int): List<ByteArray> {
        val result = ArrayList<ByteArray>()
        var offset = 0
        while (offset < jpeg.scan.size) {
            val packet = ByteArrayOutputStream()
            packet.write(0)
            packet.write(offset shr 16); packet.write(offset shr 8); packet.write(offset)
            packet.write(type); packet.write(q); packet.write(width / 8); packet.write(height / 8)
            if (type >= 64) { packet.write(0); packet.write(4); packet.write(0xFF); packet.write(0xFF) }
            if (offset == 0 && q >= 128) {
                packet.write(0); packet.write(0)
                packet.write(jpeg.tables.size shr 8); packet.write(jpeg.tables.size)
                packet.write(jpeg.tables)
            }
            val size = minOf(mtu, jpeg.scan.size - offset)
            packet.write(jpeg.scan, offset, size)
            offset += size
            result.add(packet.toByteArray())
        }
        return result
    }

    private fun testImage(width: Int, height: Int) = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
        for (y in 0 until height) for (x in 0 until width)
            setRGB(x, y, ((x * 4) shl 16) or ((y * 5) shl 8) or ((x + y) * 2))
    }

    private fun pixels(jpeg: ByteArray): IntArray {
        val image = ImageIO.read(ByteArrayInputStream(jpeg))
        return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
    }

    @Test
    fun inBandTablesFragmented() {
        val (original, jpeg) = encode(testImage(64, 48))
        val parser = RtpJpegParser()
        val packets = packets(jpeg, 1, 255, 64, 48, 100)
        assertTrue(packets.size > 2)
        var frame: ByteArray? = null
        packets.forEachIndexed { i, p ->
            frame = parser.processRtpPacketAndGetNalUnit(p, p.size, i == packets.lastIndex)
            if (i < packets.lastIndex) assertNull(frame)
        }
        assertNotNull(frame)
        // Decodes to the same picture as the original JPEG
        assertArrayEquals(pixels(original), pixels(frame!!))
    }

    @Test
    fun cachedTablesForQ128() {
        val (original, jpeg) = encode(testImage(32, 32))
        val parser = RtpJpegParser()
        val first = packets(jpeg, 1, 128, 32, 32, 10_000).single()
        assertNotNull(parser.processRtpPacketAndGetNalUnit(first, first.size, true))
        // Next frame with tables length 0
        val second = packets(Jpeg(ByteArray(0), jpeg.scan), 1, 128, 32, 32, 10_000).single()
        val frame = parser.processRtpPacketAndGetNalUnit(second, second.size, true)
        assertArrayEquals(pixels(original), pixels(frame!!))
    }

    @Test
    fun lostFragmentDropsFrame() {
        val (_, jpeg) = encode(testImage(64, 48))
        val parser = RtpJpegParser()
        val packets = packets(jpeg, 1, 255, 64, 48, 100)
        parser.processRtpPacketAndGetNalUnit(packets[0], packets[0].size, false)
        val last = packets.last()
        assertNull(parser.processRtpPacketAndGetNalUnit(last, last.size, true))
    }

    @Test
    fun q50IsStandardTable() {
        val tables = RtpJpegParser.makeTables(50)
        assertEquals(16, tables[0].toInt())
        assertEquals(99, tables[63].toInt())
        assertEquals(17, tables[64].toInt())
    }

    @Test
    fun restartMarkerTypeAddsDri() {
        val header = RtpJpegParser.makeHeader(1, 64, 48, RtpJpegParser.makeTables(80), 0, 4)
        val dri = byteArrayOf(0xFF.toByte(), 0xDD.toByte(), 0, 4, 0, 4)
        assertTrue((0..header.size - dri.size).any { i -> dri.indices.all { header[i + it] == dri[it] } })
    }
}
