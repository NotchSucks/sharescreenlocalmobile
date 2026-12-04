package com.sharescreen.local

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/** H.264 parameter sets of the current encoder output. NAL units without start codes. */
class AvcConfig(val sps: ByteArray, val pps: ByteArray, val width: Int, val height: Int) {
    /** RFC 6381 codec string, e.g. avc1.42C01F, needed by the browser's MediaSource. */
    val codecString: String
        get() = "avc1." + String.format("%02X%02X%02X", sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF)
}

/**
 * Minimal fragmented-MP4 writer: one init segment (ftyp + moov) and one moof + mdat per
 * video frame. Browsers play this live through Media Source Extensions with hardware
 * decoding, which is far cheaper than JPEG frames on both ends.
 */
object Mp4 {
    const val TIMESCALE = 90_000

    // ------------------------------------------------------------ Annex B helpers

    /** Splits Annex B data (00 00 01 / 00 00 00 01 start codes) into NAL units. */
    fun splitNals(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<ByteArray> {
        val end = offset + length
        val starts = ArrayList<Int>() // index of first NAL byte
        var i = offset
        while (i + 2 < end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) {
                    starts.add(i + 3); i += 3; continue
                } else if (data[i + 2].toInt() == 0 && i + 3 < end && data[i + 3].toInt() == 1) {
                    starts.add(i + 4); i += 4; continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return if (length > 0) listOf(data.copyOfRange(offset, end)) else emptyList()
        val nals = ArrayList<ByteArray>(starts.size)
        for ((k, s) in starts.withIndex()) {
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else end
            // Trim the extra zero of a 4-byte start code and trailing zeros.
            while (e > s && data[e - 1].toInt() == 0) e--
            if (e > s) nals.add(data.copyOfRange(s, e))
        }
        return nals
    }

    fun nalType(nal: ByteArray) = nal[0].toInt() and 0x1F

    /** Converts an encoded frame to MP4 sample format (4-byte lengths), dropping SPS/PPS/AUD. */
    fun toSample(nals: List<ByteArray>): ByteArray {
        val keep = nals.filter { val t = nalType(it); t != 7 && t != 8 && t != 9 }
        val out = ByteArray(keep.sumOf { it.size + 4 })
        var p = 0
        for (n in keep) {
            val len = n.size
            out[p] = (len ushr 24).toByte(); out[p + 1] = (len ushr 16).toByte()
            out[p + 2] = (len ushr 8).toByte(); out[p + 3] = len.toByte()
            System.arraycopy(n, 0, out, p + 4, len)
            p += 4 + len
        }
        return out
    }

    // ------------------------------------------------------------ boxes

    private inline fun bytes(block: DataOutputStream.() -> Unit): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).apply(block).flush()
        return bos.toByteArray()
    }

    private fun box(type: String, vararg parts: ByteArray): ByteArray = bytes {
        writeInt(8 + parts.sumOf { it.size })
        writeBytes(type)
        parts.forEach { write(it) }
    }

    private fun fullBox(type: String, version: Int, flags: Int, vararg parts: ByteArray): ByteArray =
        box(type, bytes { writeInt((version shl 24) or flags) }, *parts)

    private val MATRIX = intArrayOf(0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)

    fun initSegment(cfg: AvcConfig): ByteArray {
        val ftyp = box("ftyp", bytes {
            writeBytes("isom"); writeInt(0x200)
            writeBytes("isom"); writeBytes("iso2"); writeBytes("avc1"); writeBytes("mp41"); writeBytes("iso5")
        })
        val mvhd = fullBox("mvhd", 0, 0, bytes {
            writeInt(0); writeInt(0)            // creation / modification time
            writeInt(1000); writeInt(0)         // timescale, duration
            writeInt(0x00010000); writeShort(0x0100); writeShort(0)
            writeInt(0); writeInt(0)
            MATRIX.forEach { writeInt(it) }
            repeat(6) { writeInt(0) }           // pre_defined
            writeInt(2)                         // next_track_ID
        })
        val tkhd = fullBox("tkhd", 0, 0x3, bytes {
            writeInt(0); writeInt(0)
            writeInt(1); writeInt(0)            // track_ID, reserved
            writeInt(0)                         // duration
            writeInt(0); writeInt(0)
            writeShort(0); writeShort(0); writeShort(0); writeShort(0)
            MATRIX.forEach { writeInt(it) }
            writeInt(cfg.width shl 16); writeInt(cfg.height shl 16)
        })
        val mdhd = fullBox("mdhd", 0, 0, bytes {
            writeInt(0); writeInt(0)
            writeInt(TIMESCALE); writeInt(0)
            writeShort(0x55C4); writeShort(0)   // language "und"
        })
        val hdlr = fullBox("hdlr", 0, 0, bytes {
            writeInt(0); writeBytes("vide"); writeInt(0); writeInt(0); writeInt(0)
            writeBytes("VideoHandler"); writeByte(0)
        })
        val vmhd = fullBox("vmhd", 0, 1, bytes { writeShort(0); writeShort(0); writeShort(0); writeShort(0) })
        val dinf = box("dinf", fullBox("dref", 0, 0, bytes { writeInt(1) }, fullBox("url ", 0, 1)))
        val avcC = box("avcC", bytes {
            writeByte(1)
            writeByte(cfg.sps[1].toInt()); writeByte(cfg.sps[2].toInt()); writeByte(cfg.sps[3].toInt())
            writeByte(0xFF)                     // 4-byte NAL lengths
            writeByte(0xE1); writeShort(cfg.sps.size); write(cfg.sps)
            writeByte(1); writeShort(cfg.pps.size); write(cfg.pps)
        })
        val avc1 = box("avc1", bytes {
            repeat(6) { writeByte(0) }; writeShort(1)       // reserved, data_reference_index
            writeShort(0); writeShort(0); writeInt(0); writeInt(0); writeInt(0)
            writeShort(cfg.width); writeShort(cfg.height)
            writeInt(0x00480000); writeInt(0x00480000)      // 72 dpi
            writeInt(0); writeShort(1)                      // reserved, frame_count
            write(ByteArray(32))                            // compressor name
            writeShort(0x0018); writeShort(0xFFFF)          // depth, pre_defined = -1
        }, avcC)
        val stsd = fullBox("stsd", 0, 0, bytes { writeInt(1) }, avc1)
        val empty4 = bytes { writeInt(0) }
        val stbl = box(
            "stbl", stsd,
            fullBox("stts", 0, 0, empty4), fullBox("stsc", 0, 0, empty4),
            fullBox("stsz", 0, 0, bytes { writeInt(0); writeInt(0) }), fullBox("stco", 0, 0, empty4)
        )
        val minf = box("minf", vmhd, dinf, stbl)
        val mdia = box("mdia", mdhd, hdlr, minf)
        val trak = box("trak", tkhd, mdia)
        val mvex = box("mvex", fullBox("trex", 0, 0, bytes { writeInt(1); writeInt(1); writeInt(0); writeInt(0); writeInt(0) }))
        val moov = box("moov", mvhd, trak, mvex)
        return ftyp + moov
    }

    /** One frame as moof + mdat. [sample] is in MP4 format (see [toSample]). */
    fun fragment(sequence: Int, baseTime: Long, duration: Int, keyFrame: Boolean, sample: ByteArray): ByteArray {
        val header = fragmentHeader(sequence, baseTime, duration, keyFrame, sample.size)
        val out = ByteArray(header.size + sample.size)
        System.arraycopy(header, 0, out, 0, header.size)
        System.arraycopy(sample, 0, out, header.size, sample.size)
        return out
    }

    /**
     * moof + mdat header for one frame (108 bytes). The sample bytes follow directly, so the
     * server can write the shared frame data to each viewer without copying it.
     */
    fun fragmentHeader(sequence: Int, baseTime: Long, duration: Int, keyFrame: Boolean, sampleSize: Int): ByteArray {
        val moofSize = 8 + 16 + (8 + 16 + 20 + 32) // moof(mfhd, traf(tfhd, tfdt v1, trun))
        val out = ByteArray(moofSize + 8)
        var p = 0
        fun i32(v: Int) { out[p] = (v ushr 24).toByte(); out[p + 1] = (v ushr 16).toByte(); out[p + 2] = (v ushr 8).toByte(); out[p + 3] = v.toByte(); p += 4 }
        fun tag(s: String) { for (c in s) out[p++] = c.code.toByte() }
        i32(moofSize); tag("moof")
        i32(16); tag("mfhd"); i32(0); i32(sequence)
        i32(76); tag("traf")
        i32(16); tag("tfhd"); i32(0x020000); i32(1)                       // default-base-is-moof, track 1
        i32(20); tag("tfdt"); i32(0x01000000); i32((baseTime ushr 32).toInt()); i32(baseTime.toInt())
        i32(32); tag("trun"); i32(0x000701); i32(1)                       // offset, duration, size, flags
        i32(moofSize + 8)                                                 // data offset (to mdat payload)
        i32(duration); i32(sampleSize)
        i32(if (keyFrame) 0x02000000 else 0x01010000)
        i32(8 + sampleSize); tag("mdat")
        return out
    }
}
