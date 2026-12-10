package compressedge.joshattic.us.mp4

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Minimal, dependency-free ISO-BMFF (MP4) box tree.
 *
 * Only the boxes we need to inspect or rewrite are parsed as containers; everything
 * else is kept as an opaque payload. This keeps the patcher fast (moov only, a few
 * hundred KB) and makes unknown vendor boxes survive untouched.
 */
internal class Mp4Box(
    val type: String,
    var payload: ByteArray,
    var children: MutableList<Mp4Box>? = null,
    var prefix: ByteArray = EMPTY,
) {
    fun serializedSize(): Long =
        8L + prefix.size + (children?.sumOf { it.serializedSize() } ?: payload.size.toLong())

    fun serialize(): ByteArray {
        val body = ByteArrayOutputStream()
        val kids = children
        if (kids != null) {
            body.write(prefix)
            for (child in kids) body.write(child.serialize())
        } else {
            body.write(payload)
        }
        val bodyBytes = body.toByteArray()
        val total = 8L + bodyBytes.size
        val out = ByteArrayOutputStream()
        if (total > 0xFFFF_FFFFL) {
            out.writeInt(1)
            out.writeType(type)
            out.writeLong(total + 8)
        } else {
            out.writeInt(total.toInt())
            out.writeType(type)
        }
        out.write(bodyBytes)
        return out.toByteArray()
    }

    fun copy(): Mp4Box = Mp4Box(
        type,
        payload.copyOf(),
        children?.map { it.copy() }?.toMutableList(),
        prefix.copyOf(),
    )

    fun child(type: String): Mp4Box? = children?.firstOrNull { it.type == type }

    fun childAll(type: String): List<Mp4Box> = children?.filter { it.type == type }.orEmpty()

    fun bytes(): ByteArray = serialize()

    companion object {
        val EMPTY = ByteArray(0)

        private val META_CHILDREN = setOf("hdlr", "keys", "ilst", "free", "skip", "mdir", "ID32")
        private val CONTAINERS = setOf(
            "moov", "trak", "mdia", "minf", "stbl", "edts", "dinf", "mvex", "moof", "traf",
            "mfra", "udta", "ilst", "tref", "ipro", "sinf", "schi",
        )
        private val VIDEO_ENTRIES = setOf("hev1", "hvc1", "avc1", "avc3", "mp4v", "encv", "dvhe", "dvh1")
        private val AUDIO_ENTRIES = setOf("mp4a", "ac-3", "ec-3", "opus", "alac", "enca", "fLaC")

        fun parseBoxes(data: ByteArray, from: Int, to: Int): MutableList<Mp4Box> {
            val out = ArrayList<Mp4Box>()
            var p = from
            while (p + 8 <= to) {
                val size32 = readInt(data, p).toLong() and 0xFFFF_FFFFL
                val type = readType(data, p + 4)
                var header = 8
                var size = size32
                if (size32 == 1L) {
                    if (p + 16 > to) break
                    size = readLong(data, p + 8)
                    header = 16
                } else if (size32 == 0L) {
                    size = (to - p).toLong()
                }
                if (size < header || p + size > to) {
                    // Truncated trailer (some muxers pad with zeros): stop.
                    break
                }
                val payloadLen = (size - header).toInt()
                val payloadStart = p + header
                val parsed = parseOne(data, payloadStart, payloadLen, type)
                out.add(parsed)
                p += size.toInt()
            }
            return out
        }

        private fun parseOne(data: ByteArray, start: Int, len: Int, type: String): Mp4Box {
            val end = start + len
            return when {
                type == "meta" -> {
                    // ISO `meta` is a FullBox (4-byte version/flags), but Android's
                    // MediaMuxer and QuickTime write a bare box with no version/flags.
                    // Detect by looking at what parses as a child box.
                    val hasVersionFlags = len >= 8 && readInt(data, start) >= 8
                    val bare: List<Mp4Box> = if (hasVersionFlags) parseBoxes(data, start, end) else emptyList()
                    val bareOk = bare.firstOrNull()?.type in META_CHILDREN
                    val withPrefix: List<Mp4Box> = if (len >= 12) parseBoxes(data, start + 4, end) else emptyList()
                    val prefixOk = withPrefix.firstOrNull()?.type in META_CHILDREN
                    val prefix = if (prefixOk && !bareOk) data.copyOfRange(start, start + 4) else EMPTY
                    val kids = if (prefix.isEmpty()) bare else withPrefix
                    if (kids.isEmpty() && len > 0) {
                        Mp4Box(type, data.copyOfRange(start, end))
                    } else {
                        Mp4Box(type, EMPTY, kids.toMutableList(), prefix)
                    }
                }

                type == "stsd" -> {
                    val prefix = if (len >= 8) data.copyOfRange(start, start + 8) else EMPTY
                    val kids = parseBoxes(data, start + prefix.size, end)
                    Mp4Box(type, EMPTY, kids.toMutableList(), prefix)
                }

                type in VIDEO_ENTRIES -> {
                    val prefix = if (len >= 78) data.copyOfRange(start, start + 78) else EMPTY
                    val kids = parseBoxes(data, start + prefix.size, end)
                    Mp4Box(type, EMPTY, kids.toMutableList(), prefix)
                }

                type in AUDIO_ENTRIES -> {
                    // 8-byte SampleEntry + 20-byte AudioSampleEntry fields = 28;
                    // the codec box (esds/alac/...) follows immediately.
                    val prefix = if (len >= 28) data.copyOfRange(start, start + 28) else EMPTY
                    val kids = parseBoxes(data, start + prefix.size, end)
                    Mp4Box(type, EMPTY, kids.toMutableList(), prefix)
                }

                type in CONTAINERS -> {
                    val kids = parseBoxes(data, start, end)
                    // Some containers are empty / padded; keep bytes if parsing consumed nothing.
                    if (kids.isEmpty() && len > 0) {
                        Mp4Box(type, data.copyOfRange(start, end))
                    } else {
                        Mp4Box(type, EMPTY, kids)
                    }
                }

                else -> Mp4Box(type, data.copyOfRange(start, end))
            }
        }

        fun readType(data: ByteArray, at: Int): String {
            val chars = CharArray(4)
            for (i in 0 until 4) chars[i] = (data[at + i].toInt() and 0xFF).toChar()
            return String(chars)
        }

        fun readInt(data: ByteArray, at: Int): Int =
            ((data[at].toInt() and 0xFF) shl 24) or
                ((data[at + 1].toInt() and 0xFF) shl 16) or
                ((data[at + 2].toInt() and 0xFF) shl 8) or
                (data[at + 3].toInt() and 0xFF)

        fun readLong(data: ByteArray, at: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (data[at + i].toLong() and 0xFF)
            return v
        }

        fun putInt(out: ByteArray, at: Int, v: Int) {
            out[at] = (v ushr 24).toByte()
            out[at + 1] = (v ushr 16).toByte()
            out[at + 2] = (v ushr 8).toByte()
            out[at + 3] = v.toByte()
        }

        fun putLong(out: ByteArray, at: Int, v: Long) {
            for (i in 0 until 8) out[at + i] = (v ushr (56 - 8 * i)).toByte()
        }

        fun u32(data: ByteArray, at: Int): Long = readInt(data, at).toLong() and 0xFFFF_FFFFL

        fun u64(data: ByteArray, at: Int): Long = readLong(data, at)
    }
}

private fun ByteArrayOutputStream.writeInt(v: Int) {
    write(v ushr 24 and 0xFF)
    write(v ushr 16 and 0xFF)
    write(v ushr 8 and 0xFF)
    write(v and 0xFF)
}

private fun ByteArrayOutputStream.writeType(type: String) {
    for (i in 0 until 4) write(if (i < type.length) type[i].code and 0xFF else 0)
}

private fun ByteArrayOutputStream.writeLong(v: Long) {
    for (i in 0 until 8) write((v ushr (56 - 8 * i)).toInt() and 0xFF)
}

internal data class TopLevelBox(val type: String, val offset: Long, val headerSize: Int, val size: Long) {
    val payloadOffset: Long get() = offset + headerSize
    val payloadSize: Long get() = size - headerSize
}

internal object Mp4File {
    fun topLevel(file: File): List<TopLevelBox> {
        val out = ArrayList<TopLevelBox>()
        RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            var pos = 0L
            val header = ByteArray(16)
            while (pos + 8 <= len) {
                raf.seek(pos)
                raf.readFully(header, 0, 8)
                var size = Mp4Box.u32(header, 0)
                val type = Mp4Box.readType(header, 4)
                var headerSize = 8
                if (size == 1L) {
                    if (pos + 16 > len) break
                    raf.readFully(header, 8, 8)
                    size = Mp4Box.readLong(header, 8)
                    headerSize = 16
                } else if (size == 0L) {
                    size = len - pos
                }
                if (size < headerSize || pos + size > len) break
                out.add(TopLevelBox(type, pos, headerSize, size))
                pos += size
            }
        }
        return out
    }

    fun read(file: File, box: TopLevelBox): ByteArray {
        val bytes = ByteArray(box.size.toInt())
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(box.offset)
            raf.readFully(bytes)
        }
        return bytes
    }

    fun moov(file: File, boxes: List<TopLevelBox> = topLevel(file)): TopLevelBox? =
        boxes.firstOrNull { it.type == "moov" }

    /**
     * Replaces the moov box in place. Only valid when moov is the last box (which is
     * how Android's MediaMuxer writes MP4). Trailing free/skip padding is dropped.
     */
    fun replaceMoov(file: File, moov: TopLevelBox, boxes: List<TopLevelBox>, newMoov: ByteArray) {
        val after = boxes.filter { it.offset >= moov.offset + moov.size }
        val bad = after.firstOrNull { it.type != "free" && it.type != "skip" }
        require(bad == null) {
            "moov is not the last box (found ${bad?.type} at ${bad?.offset}); refusing in-place patch"
        }
        FileChannel.open(file.toPath(), java.nio.file.StandardOpenOption.WRITE).use { ch ->
            ch.truncate(moov.offset)
            ch.position(moov.offset)
            var buf = ByteBuffer.wrap(newMoov)
            while (buf.hasRemaining()) ch.write(buf)
            ch.force(true)
        }
    }

    fun parseMoovTree(moovBytes: ByteArray): Mp4Box {
        val list = Mp4Box.parseBoxes(moovBytes, 0, moovBytes.size)
        require(list.size == 1 && list[0].type == "moov") { "invalid moov payload" }
        return list[0]
    }
}





