package compressedge.joshattic.us.mp4

import java.io.File

/** creation_time / modification_time in MP4 epoch seconds (1904-01-01T00:00:00Z). */
data class BoxTimes(val creation: Long, val modification: Long)

data class TrackTimes(
    val handler: String,
    val trackId: Long,
    val tkhd: BoxTimes?,
    val mdhd: BoxTimes?,
)

data class Mp4Metadata(
    val mvhd: BoxTimes?,
    val tracks: List<TrackTimes>,
    val videoEntryType: String?,
    val colorBoxes: Map<String, ByteArray>,
    val hasUdta: Boolean,
)

data class PatchReport(
    val moovOffset: Long,
    val oldMoovSize: Long,
    val newMoovSize: Long,
    val patchedBoxes: List<String>,
    val insertedBoxes: List<String>,
    val tracksPatched: Int,
)

class Mp4PatchException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Rewrites the metadata MediaMuxer cannot carry over:
 *
 *  - mvhd / tkhd / mdhd creation_time + modification_time, using the source values
 *    (MP4 epoch, 1904), upgrading version-0 boxes to version-1 when a 64-bit value
 *    does not fit;
 *  - the source `udta` copied as a whole (©xyz location, ©day, Apple/Android
 *    keys), including a top-level `udta`; target-only boxes are kept;
 *  - HDR/colour boxes inside the video sample entry (`colr`, `mdcv`, `clli`,
 *    `pasp`, `clap`) so 10-bit HLG/PQ streams keep arib-std-b67 / smpte2084 + bt2020.
 *
 * Operates in place on the muxer output, whose `moov` is the last box. Only the
 * moov is rewritten; `mdat` and every sample offset stay exactly where they were.
 */
object Mp4TimePatcher {

    private val COLOR_BOX_TYPES = listOf("colr", "mdcv", "clli", "pasp", "clap")

    fun readMetadata(file: File): Mp4Metadata {
        val boxes = Mp4File.topLevel(file)
        val moovTop = Mp4File.moov(file, boxes)
            ?: throw Mp4PatchException("no moov box in ${file.name}")
        val moov = Mp4File.parseMoovTree(Mp4File.read(file, moovTop))
        return readMetadata(moov, file, boxes)
    }

    private fun readMetadata(moov: Mp4Box, file: File, top: List<TopLevelBox>): Mp4Metadata {
        val mvhd = moov.child("mvhd")?.let(::readTimes)
        val tracks = moov.childAll("trak").map { trak ->
            val mdia = trak.child("mdia")
            val hdlr = mdia?.child("hdlr")
            val handler = handlerType(hdlr)
            TrackTimes(
                handler = handler,
                trackId = trak.child("tkhd")?.let(::trackId) ?: -1,
                tkhd = trak.child("tkhd")?.let(::readTimes),
                mdhd = mdia?.child("mdhd")?.let(::readTimes),
            )
        }
        val videoTrak = moov.childAll("trak").firstOrNull { handlerType(it.child("mdia")?.child("hdlr")) == "vide" }
        val entry = videoTrak?.let(::videoEntryOfTrak)
        val color = LinkedHashMap<String, ByteArray>()
        entry?.children?.forEach { child ->
            if (child.type in COLOR_BOX_TYPES) color[child.type] = child.payload
        }
        val udta = sourceUdta(moov, file, top)
        return Mp4Metadata(
            mvhd = mvhd,
            tracks = tracks,
            videoEntryType = entry?.type,
            colorBoxes = color,
            hasUdta = udta != null,
        )
    }

    /**
     * Source `udta`, preferring the moov child. Some Android muxers write a
     * top-level `udta` instead; parse that box straight from the file.
     */
    private fun sourceUdta(moov: Mp4Box, file: File, top: List<TopLevelBox>): Mp4Box? {
        moov.child("udta")?.let { return it }
        val topUdta = top.firstOrNull { it.type == "udta" } ?: return null
        val bytes = ByteArray(topUdta.size.toInt())
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(topUdta.offset)
            raf.readFully(bytes)
        }
        return Mp4Box.parseBoxes(bytes, 0, bytes.size).firstOrNull()
    }

    fun patch(
        target: File,
        source: File,
        copyUdta: Boolean = true,
        copyColorBoxes: Boolean = true,
    ): PatchReport {
        if (!target.isFile || target.length() < 16) throw Mp4PatchException("target missing/empty: ${target.name}")
        if (!source.isFile) throw Mp4PatchException("source missing: ${source.name}")

        val srcBoxes = Mp4File.topLevel(source)
        val srcMoovTop = Mp4File.moov(source, srcBoxes)
            ?: throw Mp4PatchException("source has no moov: ${source.name}")
        val srcMoov = Mp4File.parseMoovTree(Mp4File.read(source, srcMoovTop))
        val srcMeta = readMetadata(srcMoov, source, srcBoxes)

        val tgtBoxes = Mp4File.topLevel(target)
        val tgtMoovTop = Mp4File.moov(target, tgtBoxes)
            ?: throw Mp4PatchException("target has no moov: ${target.name}")
        val tgtMoov = Mp4File.parseMoovTree(Mp4File.read(target, tgtMoovTop))

        val patched = ArrayList<String>()
        val inserted = ArrayList<String>()

        // 1. mvhd
        if (srcMeta.mvhd != null && (srcMeta.mvhd.creation != 0L || srcMeta.mvhd.modification != 0L)) {
            tgtMoov.child("mvhd")?.let { box ->
                writeTimes(box, srcMeta.mvhd)
                patched.add("mvhd")
            }
        }

        // 2. tkhd / mdhd, matched by handler (video/audio) in order.
        val srcTracks = srcMeta.tracks
        val used = HashSet<Int>()
        var tracksPatched = 0
        for (trak in tgtMoov.childAll("trak")) {
            val mdia = trak.child("mdia")
            val handler = handlerType(mdia?.child("hdlr"))
            var idx = srcTracks.indexOfFirst { it.handler == handler && !used.contains(srcTracks.indexOf(it)) }
            if (idx < 0) idx = srcTracks.indices.firstOrNull { !used.contains(it) } ?: -1
            if (idx < 0) continue
            used.add(idx)
            val src = srcTracks[idx]
            var touched = false
            if (src.tkhd != null && (src.tkhd.creation != 0L || src.tkhd.modification != 0L)) {
                trak.child("tkhd")?.let { writeTimes(it, src.tkhd); touched = true }
            }
            if (src.mdhd != null && (src.mdhd.creation != 0L || src.mdhd.modification != 0L)) {
                mdia?.child("mdhd")?.let { writeTimes(it, src.mdhd); touched = true }
            }
            if (touched) {
                tracksPatched++
                patched.add("trak[$handler]")
            }
        }

        // 3. udta (©xyz, ©day, ...). MediaMuxer never writes it. Take the source
        //    block as a whole, including a top-level udta that some muxers write
        //    outside moov; keep target-only children (the muxer's encoder tag)
        //    when the source has no box of the same type.
        if (copyUdta) {
            val srcUdta = sourceUdta(srcMoov, source, srcBoxes)
            if (srcUdta != null) {
                val srcKids = srcUdta.children
                val tgtUdta = tgtMoov.child("udta")
                if (srcKids == null || srcKids.isEmpty()) {
                    if (tgtUdta == null) {
                        tgtMoov.children?.add(srcUdta.copy())
                        inserted.add("udta")
                    }
                } else if (tgtUdta == null) {
                    tgtMoov.children?.add(srcUdta.copy())
                    inserted.add("udta")
                } else {
                    val srcTypes = srcKids.map { it.type }.toSet()
                    val targetOnly = tgtUdta.children.orEmpty()
                        .filter { it.type !in srcTypes }
                        .map { it.copy() }
                    tgtUdta.children?.clear()
                    tgtUdta.children?.addAll(srcKids.map { it.copy() })
                    tgtUdta.children?.addAll(targetOnly)
                    inserted.add("udta/*")
                }
            }
        }

        // 4. colour / HDR static metadata inside the video sample entry.
        if (copyColorBoxes && srcMeta.colorBoxes.isNotEmpty()) {
            val videoTrak = tgtMoov.childAll("trak").firstOrNull {
                handlerType(it.child("mdia")?.child("hdlr")) == "vide"
            }
            val entry = videoTrak?.let(::videoEntryOfTrak)
            if (entry != null) {
                for ((type, payload) in srcMeta.colorBoxes) {
                    val kids = entry.children ?: continue
                    val existingIdx = kids.indexOfFirst { it.type == type }
                    val box = Mp4Box(type, payload.copyOf())
                    if (existingIdx >= 0) {
                        kids[existingIdx] = box
                        patched.add(type)
                    } else {
                        kids.add(box)
                        inserted.add(type)
                    }
                }
            }
        }

        val newMoov = tgtMoov.serialize()
        Mp4File.replaceMoov(target, tgtMoovTop, tgtBoxes, newMoov)

        return PatchReport(
            moovOffset = tgtMoovTop.offset,
            oldMoovSize = tgtMoovTop.size,
            newMoovSize = newMoov.size.toLong(),
            patchedBoxes = patched,
            insertedBoxes = inserted,
            tracksPatched = tracksPatched,
        )
    }


    /**
     * Rewrites the video sample entry colour information to plain BT.709 / SDR.
     * Used only when a 10-bit HDR source is force-compressed to 8-bit: carrying
     * `arib-std-b67` on an 8-bit stream would be a lie that players act on.
     * Returns true when a colour box was written.
     */
    fun forceBt709(target: File): Boolean {
        if (!target.isFile || target.length() < 16) throw Mp4PatchException("target missing/empty: ${target.name}")
        val boxes = Mp4File.topLevel(target)
        val moovTop = Mp4File.moov(target, boxes) ?: throw Mp4PatchException("target has no moov: ${target.name}")
        val moov = Mp4File.parseMoovTree(Mp4File.read(target, moovTop))
        val videoTrak = moov.childAll("trak").firstOrNull {
            handlerType(it.child("mdia")?.child("hdlr")) == "vide"
        } ?: throw Mp4PatchException("target has no video track")
        val entry = videoEntryOfTrak(videoTrak) ?: throw Mp4PatchException("target video entry missing")
        val kids = entry.children ?: throw Mp4PatchException("video entry is not parsed")
        kids.removeAll { it.type == "colr" || it.type == "clli" || it.type == "mdcv" || it.type == "dvcC" || it.type == "dvvC" }
        val payload = ByteArray(11)
        payload[0] = 'n'.code.toByte(); payload[1] = 'c'.code.toByte()
        payload[2] = 'l'.code.toByte(); payload[3] = 'x'.code.toByte()
        // primaries = 1 (BT.709), transfer = 1 (BT.709), matrix = 1 (BT.709), limited range.
        putShort(payload, 4, 1); putShort(payload, 6, 1); putShort(payload, 8, 1); payload[10] = 0
        kids.add(Mp4Box("colr", payload))
        val newMoov = moov.serialize()
        Mp4File.replaceMoov(target, moovTop, boxes, newMoov)
        return true
    }

    private fun putShort(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 8).toByte(); b[off + 1] = v.toByte()
    }
    // ---- box field helpers ----

    internal fun readTimes(box: Mp4Box): BoxTimes? {
        val p = box.payload
        if (p.size < 20) return null
        val version = p[0].toInt() and 0xFF
        return if (version == 1) {
            if (p.size < 20) return null
            BoxTimes(Mp4Box.readLong(p, 4), Mp4Box.readLong(p, 12))
        } else {
            BoxTimes(Mp4Box.u32(p, 4), Mp4Box.u32(p, 8))
        }
    }

    /**
     * Writes times following the box's own version. A version-0 box is upgraded to
     * version 1 when a source value needs more than 32 bits (moov is re-serialised,
     * so growing the box is safe).
     */
    internal fun writeTimes(box: Mp4Box, times: BoxTimes) {
        val p = box.payload
        if (p.size < 20) throw Mp4PatchException("${box.type} too small for times")
        val version = p[0].toInt() and 0xFF
        val needs64 = times.creation > 0xFFFF_FFFFL || times.modification > 0xFFFF_FFFFL
        if (version == 0 && needs64) {
            val np = ByteArray(p.size + 8)
            np[0] = 1
            np[1] = p[1]
            np[2] = p[2]
            np[3] = p[3]
            Mp4Box.putLong(np, 4, times.creation)
            Mp4Box.putLong(np, 12, times.modification)
            System.arraycopy(p, 12, np, 20, p.size - 12)
            box.payload = np
        } else if (version == 1) {
            Mp4Box.putLong(p, 4, times.creation)
            Mp4Box.putLong(p, 12, times.modification)
        } else {
            Mp4Box.putInt(p, 4, times.creation.toInt())
            Mp4Box.putInt(p, 8, times.modification.toInt())
        }
    }

    internal fun handlerType(hdlr: Mp4Box?): String {
        val p = hdlr?.payload ?: return ""
        if (p.size < 12) return ""
        return Mp4Box.readType(p, 8)
    }

    internal fun trackId(tkhd: Mp4Box): Long {
        val p = tkhd.payload
        if (p.size < 16) return -1
        return if ((p[0].toInt() and 0xFF) == 1) {
            if (p.size < 24) return -1
            Mp4Box.u32(p, 20)
        } else {
            Mp4Box.u32(p, 12)
        }
    }

    internal fun videoSampleEntry(moov: Mp4Box): Mp4Box? {
        for (trak in moov.childAll("trak")) {
            val mdia = trak.child("mdia") ?: continue
            if (handlerType(mdia.child("hdlr")) != "vide") continue
            videoEntryOfTrak(trak)?.let { return it }
        }
        return null
    }

    internal fun videoEntryOfTrak(trak: Mp4Box): Mp4Box? {
        val mdia = trak.child("mdia") ?: return null
        val stsd = mdia.child("minf")?.child("stbl")?.child("stsd") ?: return null
        return stsd.children?.firstOrNull {
            it.type in setOf("hev1", "hvc1", "avc1", "avc3", "mp4v", "encv", "dvhe", "dvh1")
        }
    }

    internal fun videoSampleEntry(moov: Mp4Box, handler: String): Mp4Box? {
        for (trak in moov.childAll("trak")) {
            val mdia = trak.child("mdia") ?: continue
            if (handlerType(mdia.child("hdlr")) != handler) continue
            val stsd = mdia.child("minf")?.child("stbl")?.child("stsd") ?: continue
            return stsd.children?.firstOrNull()
        }
        return null
    }
}








