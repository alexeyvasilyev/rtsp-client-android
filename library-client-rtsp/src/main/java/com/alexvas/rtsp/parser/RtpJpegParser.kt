package com.alexvas.rtsp.parser

import android.util.Log
import java.io.ByteArrayOutputStream

/**
 * RTP payload format for JPEG-compressed video (RFC 2435).
 *
 * Fragments of one frame (same RTP timestamp, see [RtpVideoPacketAssembler]) are joined by their
 * fragment offset. On the marker packet a complete JFIF image is returned: SOI, DQT, DRI (restart
 * marker types 64-127), SOF0, standard Huffman tables (RFC 2435 Appendix B), SOS, scan data, EOI.
 *
 * Supported types: 0/64 (YUV 4:2:2) and 1/65 (YUV 4:2:0). Quantization tables are calculated
 * from Q (1-99, RFC 2435 Appendix A) or taken from the in-band quantization table header
 * (Q 128-255). Tables of Q 128-254 may be sent only once (length 0 later), so they are cached.
 */
class RtpJpegParser : RtpParser() {

    private var scan = ByteArrayOutputStream()
    private var header: ByteArray? = null
    private var frameStarted = false
    private val cachedTables = HashMap<Int, ByteArray>()
    private val cachedPrecision = HashMap<Int, Int>()

    override fun processRtpPacketAndGetNalUnit(data: ByteArray, length: Int, marker: Boolean): ByteArray? {
        if (DEBUG) Log.v(TAG, "processRtpPacketAndGetNalUnit(length=$length, marker=$marker)")
        if (length < MAIN_HEADER_SIZE || length > data.size) {
            reset()
            return null
        }
        // Main JPEG header: type-specific(8), fragment offset(24), type(8), Q(8), width/8(8), height/8(8)
        val fragmentOffset = ((data[1].toInt() and 0xFF) shl 16) or
                ((data[2].toInt() and 0xFF) shl 8) or
                (data[3].toInt() and 0xFF)
        val type = data[4].toInt() and 0xFF
        val q = data[5].toInt() and 0xFF
        val width = (data[6].toInt() and 0xFF) * 8
        val height = (data[7].toInt() and 0xFF) * 8
        var pos = MAIN_HEADER_SIZE

        var restartInterval = 0
        if (type in 64..127) {
            // Restart marker header: interval(16), F(1), L(1), restart count(14)
            if (pos + 4 > length) { reset(); return null }
            restartInterval = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 4
        }
        // Types 64-127 are 0-63 with restart markers
        val baseType = type and 0x3F
        if (baseType > 1) {
            Log.w(TAG, "RTP JPEG type $type not supported")
            reset()
            return null
        }

        if (fragmentOffset == 0) {
            // New frame. Quantization table header is present only in the first fragment.
            scan = ByteArrayOutputStream(length * 16)
            frameStarted = false
            header = null
            val tables: ByteArray
            var precision = 0
            if (q >= 128) {
                // MBZ(8), precision(8), length(16), tables
                if (pos + 4 > length) { reset(); return null }
                precision = data[pos + 1].toInt() and 0xFF
                val tablesLength = ((data[pos + 2].toInt() and 0xFF) shl 8) or (data[pos + 3].toInt() and 0xFF)
                pos += 4
                if (pos + tablesLength > length) { reset(); return null }
                if (tablesLength > 0) {
                    tables = data.copyOfRange(pos, pos + tablesLength)
                    pos += tablesLength
                    // Q = 255: tables may change every frame
                    if (q != 255) {
                        cachedTables[q] = tables
                        cachedPrecision[q] = precision
                    }
                } else {
                    tables = cachedTables[q] ?: run {
                        Log.w(TAG, "No quantization tables received for Q=$q")
                        reset()
                        return null
                    }
                    precision = cachedPrecision[q] ?: 0
                }
            } else {
                tables = makeTables(q)
            }
            header = makeHeader(baseType, width, height, tables, precision, restartInterval)
            frameStarted = true
        } else if (!frameStarted || fragmentOffset != scan.size()) {
            // Missing first fragment or a gap
            if (DEBUG) Log.w(TAG, "RTP JPEG fragment offset $fragmentOffset, expected ${scan.size()}")
            reset()
            return null
        }
        scan.write(data, pos, length - pos)

        if (!marker) return null
        val h = header ?: return null
        val scanData = scan.toByteArray()
        reset()
        val hasEoi = scanData.size >= 2 &&
                scanData[scanData.size - 2] == 0xFF.toByte() && scanData[scanData.size - 1] == 0xD9.toByte()
        val frame = ByteArray(h.size + scanData.size + if (hasEoi) 0 else 2)
        System.arraycopy(h, 0, frame, 0, h.size)
        System.arraycopy(scanData, 0, frame, h.size, scanData.size)
        if (!hasEoi) {
            frame[frame.size - 2] = 0xFF.toByte()
            frame[frame.size - 1] = 0xD9.toByte()
        }
        return frame
    }

    override fun reset() {
        super.reset()
        scan = ByteArrayOutputStream()
        header = null
        frameStarted = false
    }

    companion object {
        private val TAG: String = RtpJpegParser::class.java.simpleName
        private const val DEBUG = false
        private const val MAIN_HEADER_SIZE = 8

        // RFC 2435 Appendix A / JPEG spec Table K.1 and K.2, zig-zag order
        private val LUMA_QUANTIZER = intArrayOf(
            16, 11, 12, 14, 12, 10, 16, 14,
            13, 14, 18, 17, 16, 19, 24, 40,
            26, 24, 22, 22, 24, 49, 35, 37,
            29, 40, 58, 51, 61, 60, 57, 51,
            56, 55, 64, 72, 92, 78, 64, 68,
            87, 69, 55, 56, 80, 109, 81, 87,
            95, 98, 103, 104, 103, 62, 77, 113,
            121, 112, 100, 120, 92, 101, 103, 99)
        private val CHROMA_QUANTIZER = intArrayOf(
            17, 18, 18, 24, 21, 24, 47, 26,
            26, 47, 99, 66, 56, 66, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99,
            99, 99, 99, 99, 99, 99, 99, 99)

        // RFC 2435 Appendix B / JPEG spec Annex K.3 standard Huffman tables
        private val LUM_DC_CODELENS = intArrayOf(0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0)
        private val LUM_DC_SYMBOLS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)
        private val LUM_AC_CODELENS = intArrayOf(0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7d)
        private val LUM_AC_SYMBOLS = intArrayOf(
            0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12,
            0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
            0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xa1, 0x08,
            0x23, 0x42, 0xb1, 0xc1, 0x15, 0x52, 0xd1, 0xf0,
            0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0a, 0x16,
            0x17, 0x18, 0x19, 0x1a, 0x25, 0x26, 0x27, 0x28,
            0x29, 0x2a, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39,
            0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
            0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59,
            0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
            0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79,
            0x7a, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
            0x8a, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98,
            0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5, 0xa6, 0xa7,
            0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4, 0xb5, 0xb6,
            0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3, 0xc4, 0xc5,
            0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2, 0xd3, 0xd4,
            0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda, 0xe1, 0xe2,
            0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9, 0xea,
            0xf1, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
            0xf9, 0xfa)
        private val CHM_DC_CODELENS = intArrayOf(0, 3, 1, 1, 1, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0)
        private val CHM_DC_SYMBOLS = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11)
        private val CHM_AC_CODELENS = intArrayOf(0, 2, 1, 2, 4, 4, 3, 4, 7, 5, 4, 4, 0, 1, 2, 0x77)
        private val CHM_AC_SYMBOLS = intArrayOf(
            0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21,
            0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
            0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91,
            0xa1, 0xb1, 0xc1, 0x09, 0x23, 0x33, 0x52, 0xf0,
            0x15, 0x62, 0x72, 0xd1, 0x0a, 0x16, 0x24, 0x34,
            0xe1, 0x25, 0xf1, 0x17, 0x18, 0x19, 0x1a, 0x26,
            0x27, 0x28, 0x29, 0x2a, 0x35, 0x36, 0x37, 0x38,
            0x39, 0x3a, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
            0x49, 0x4a, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58,
            0x59, 0x5a, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
            0x69, 0x6a, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78,
            0x79, 0x7a, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
            0x88, 0x89, 0x8a, 0x92, 0x93, 0x94, 0x95, 0x96,
            0x97, 0x98, 0x99, 0x9a, 0xa2, 0xa3, 0xa4, 0xa5,
            0xa6, 0xa7, 0xa8, 0xa9, 0xaa, 0xb2, 0xb3, 0xb4,
            0xb5, 0xb6, 0xb7, 0xb8, 0xb9, 0xba, 0xc2, 0xc3,
            0xc4, 0xc5, 0xc6, 0xc7, 0xc8, 0xc9, 0xca, 0xd2,
            0xd3, 0xd4, 0xd5, 0xd6, 0xd7, 0xd8, 0xd9, 0xda,
            0xe2, 0xe3, 0xe4, 0xe5, 0xe6, 0xe7, 0xe8, 0xe9,
            0xea, 0xf2, 0xf3, 0xf4, 0xf5, 0xf6, 0xf7, 0xf8,
            0xf9, 0xfa)

        /** Luma and chroma 8-bit tables for Q 1-99 (RFC 2435 Appendix A), zig-zag order. */
        internal fun makeTables(q: Int): ByteArray {
            val factor = q.coerceIn(1, 99)
            val scale = if (q < 50) 5000 / factor else 200 - factor * 2
            val tables = ByteArray(128)
            for (i in 0 until 64) {
                tables[i] = ((LUMA_QUANTIZER[i] * scale + 50) / 100).coerceIn(1, 255).toByte()
                tables[i + 64] = ((CHROMA_QUANTIZER[i] * scale + 50) / 100).coerceIn(1, 255).toByte()
            }
            return tables
        }

        /**
         * JFIF headers up to the scan data (RFC 2435 Appendix B, MakeHeaders()).
         * @param type 0 - YUV 4:2:2, 1 - YUV 4:2:0
         * @param tables quantization tables, 64 bytes each (128 if 16-bit precision bit is set)
         */
        internal fun makeHeader(type: Int, width: Int, height: Int, tables: ByteArray, precision: Int, restartInterval: Int): ByteArray {
            val out = ByteArrayOutputStream(1024)
            fun marker(m: Int) { out.write(0xFF); out.write(m) }
            fun u16(v: Int) { out.write((v shr 8) and 0xFF); out.write(v and 0xFF) }

            marker(0xD8) // SOI

            // DQT: one segment per table
            var tablePos = 0
            var tableId = 0
            while (tablePos < tables.size && tableId < 4) {
                val is16bit = (precision shr tableId) and 1 == 1
                val size = if (is16bit) 128 else 64
                if (tablePos + size > tables.size) break
                marker(0xDB)
                u16(3 + size)
                out.write(((if (is16bit) 1 else 0) shl 4) or tableId)
                out.write(tables, tablePos, size)
                tablePos += size
                tableId++
            }
            val chromaTableId = if (tableId > 1) 1 else 0

            if (restartInterval > 0) {
                marker(0xDD) // DRI
                u16(4)
                u16(restartInterval)
            }

            marker(0xC0) // SOF0
            u16(17)
            out.write(8) // sample precision
            u16(height)
            u16(width)
            out.write(3) // components
            out.write(0); out.write(if (type == 0) 0x21 else 0x22); out.write(0)
            out.write(1); out.write(0x11); out.write(chromaTableId)
            out.write(2); out.write(0x11); out.write(chromaTableId)

            huffmanTable(out, LUM_DC_CODELENS, LUM_DC_SYMBOLS, 0, 0)
            huffmanTable(out, LUM_AC_CODELENS, LUM_AC_SYMBOLS, 0, 1)
            huffmanTable(out, CHM_DC_CODELENS, CHM_DC_SYMBOLS, 1, 0)
            huffmanTable(out, CHM_AC_CODELENS, CHM_AC_SYMBOLS, 1, 1)

            marker(0xDA) // SOS
            u16(12)
            out.write(3)
            out.write(0); out.write(0x00)
            out.write(1); out.write(0x11)
            out.write(2); out.write(0x11)
            out.write(0)    // Ss
            out.write(63)   // Se
            out.write(0)    // Ah/Al
            return out.toByteArray()
        }

        private fun huffmanTable(out: ByteArrayOutputStream, codelens: IntArray, symbols: IntArray, tableNo: Int, tableClass: Int) {
            out.write(0xFF)
            out.write(0xC4) // DHT
            val length = 3 + codelens.size + symbols.size
            out.write((length shr 8) and 0xFF)
            out.write(length and 0xFF)
            out.write((tableClass shl 4) or tableNo)
            codelens.forEach { out.write(it) }
            symbols.forEach { out.write(it) }
        }
    }
}
