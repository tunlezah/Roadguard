package io.github.tunlezah.roadguard.storage

import android.media.MediaMetadataRetriever
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import kotlin.math.abs

/**
 * Rebuilds the index of a clip that was cut off before its index was written.
 *
 * An MP4 written by `MediaMuxer` keeps its index (`moov`) in memory until the recording is
 * stopped. A clip being written when the process was killed, crashed in native code, or lost its
 * power therefore holds all of its video and nothing that tells a player where the frames are --
 * and for a dashcam that clip is often the one that matters most. Its media data is still there:
 * for a video-only recording, `mdat` is the encoder's access units back to back, every NAL unit
 * prefixed by a 4-byte big-endian length. This class walks those units, finds where each frame
 * starts, and writes a **new** file holding the same media bytes followed by a fresh, minimal
 * single-track index.
 *
 * ### What it needs, and where it gets it
 *
 * * **Frame boundaries and key frames**, from the NAL units themselves: a new frame starts at an
 *   access-unit delimiter or parameter set after a slice, or at a slice that begins a picture
 *   (H.264 `first_mb_in_slice == 0`, HEVC `first_slice_segment_in_pic_flag`). Key frames are the
 *   frames holding an IDR (H.264) or an IRAP picture (HEVC).
 * * **The decoder configuration** (SPS/PPS, and VPS for HEVC). The muxer normally keeps it in the
 *   index -- exactly what is missing. For H.264 it is rebuilt from parameter sets found in the
 *   media itself when the encoder put them there; otherwise, and always for HEVC, it is copied
 *   verbatim from a *donor*: a complete clip recorded with the same codec and frame size, which
 *   the same encoder configured the same way. HEVC parameter sets found in the media itself are
 *   not used to build a configuration, so an HEVC clip with no donor is refused even when its
 *   own VPS, SPS and PPS are there.
 * * **Timing**: a constant frame rate, the one the recording was asked for. Cameras deliver
 *   frames at a slightly varying rate, so the rebuilt clip's timing is approximate -- frame N is
 *   placed at N / rate seconds -- and its length can differ from the real one by the drift that
 *   accumulated over the clip. The frames themselves, and their order, are exact.
 *
 * ### Safe by construction
 *
 * The source is only ever read. The result is written under a temporary name beside its final
 * place, synced, checked -- its own box structure first, then [Mp4Inspector], which on a phone
 * means the platform's own media reader must describe it with the expected frame size and length
 * and, when the configuration was borrowed from a donor, must decode a picture from it -- and only
 * then renamed into place. A donor's parameter sets are the encoder's usual ones, not necessarily
 * the stream's: if they differ in anything decoding depends on, the copy would read as the right
 * size and length and still not play. Any doubt is a refusal, and a refusal leaves the source
 * where the caller put it (in quarantine): an audio track expected, a codec other than H.264 or
 * HEVC, bytes that do not parse as length-prefixed NAL units, B slices (with frame reordering a
 * constant-rate timeline would put frames in the wrong place), no decoder configuration from
 * either source, a result too short to be worth keeping, or too little free space to write it.
 * Every read is bounded: a corrupt length cannot allocate, or loop, without limit.
 *
 * Checked against real clips made with `ffmpeg` (H.264 by libx264, HEVC by libx265), cut before or
 * inside their index, salvaged, and decoded frame by frame to the same pictures as the originals.
 * Not yet checked on a file truncated by a phone's own muxer, whose layout this follows from its
 * documented behaviour, not from a sample.
 */
object Mp4Salvage {

    /** What the recording was asked to be. For an indexed segment, its row says. */
    data class Spec(
        val codecMime: String,
        val widthPx: Int,
        val heightPx: Int,
        val frameRate: Int,
        val rotationDegrees: Int,
        val hasAudio: Boolean,
    )

    sealed interface Outcome {
        data class Salvaged(
            val file: File,
            val frames: Int,
            val keyFrames: Int,
            val durationMs: Long,
            val sizeBytes: Long,
            /** Bytes at the end of the source that were not part of a whole frame and were left out. */
            val droppedTailBytes: Long,
            /** "in-band parameter sets" or the donor file's name. */
            val configSource: String,
        ) : Outcome

        data class Refused(val reason: String) : Outcome
    }

    const val AVC = "video/avc"
    const val HEVC = "video/hevc"

    /** Suffix of the file a salvage writes before it has been checked. Never ends in `.mp4`. */
    const val WORK_SUFFIX = ".salvage-tmp"

    /**
     * Space that must remain free after the salvaged copy is written: the reserve Roadguard never
     * spends ([StorageBudget.MIN_RESERVE_BYTES]), so a repair can never starve the recorder.
     */
    val FREE_SPACE_MARGIN_BYTES: Long = StorageBudget.MIN_RESERVE_BYTES

    /** A single NAL unit larger than this is a corrupt length, not a frame. A 4K key frame is a few MB. */
    const val MAX_NAL_BYTES = 16 * 1024 * 1024

    /** A single frame larger than this is a corrupt stream. */
    const val MAX_SAMPLE_BYTES = 32 * 1024 * 1024

    /** One hour at 120 fps: far beyond any segment, and a few MB of tables at most. */
    const val MAX_SAMPLES = 432_000

    /** Parameter sets are tens to hundreds of bytes; anything bigger is not one. */
    private const val MAX_PARAMETER_SET_BYTES = 4 * 1024
    private const val MAX_PARAMETER_SETS = 16

    /** Bounds for reading a donor's index; a real `stsd` is a few hundred bytes. */
    private const val MAX_MOOV_BYTES = 64L * 1024 * 1024
    private const val MAX_STSD_BYTES = 64 * 1024
    private const val MAX_CHILD_BOXES = 512

    private const val COPY_BUFFER_BYTES = 64 * 1024
    private const val SLICE_HEADER_BYTES = 32

    /** Where [salvage] writes before the result is checked; the caller may clear leftovers. */
    fun workFileFor(target: File): File = File(target.parentFile, target.name + WORK_SUFFIX)

    /**
     * Writes a playable copy of [source] at [target], or says why not.
     *
     * @param donors complete clips to borrow the decoder configuration from, best first.
     * @param freeBytes free space of a directory; a parameter so tests can make the volume full.
     * @param validate the final check of the written file. On a phone, [Mp4Inspector.inspect] asks
     *   the platform's media reader to describe it.
     * @param decodesFrame whether a picture can be decoded from the written file; asked only when
     *   its configuration came from a donor. On a phone, [platformDecodesFrame].
     */
    fun salvage(
        source: File,
        target: File,
        spec: Spec,
        donors: List<File>,
        freeBytes: (File) -> Long = { it.usableSpace },
        validate: (File) -> Mp4Verdict = Mp4Inspector::inspect,
        decodesFrame: (File) -> Boolean = ::platformDecodesFrame,
    ): Outcome {
        val work = workFileFor(target)
        return try {
            salvageOrThrow(source, target, work, spec, donors, freeBytes, validate, decodesFrame)
        } catch (refusal: Refusal) {
            work.delete()
            Log.i(TAG, "not salvaged: ${source.name}: ${refusal.message}")
            Outcome.Refused(refusal.message ?: "refused")
        } catch (failure: Exception) {
            // An I/O error, or a parse that ran off the end of a buffer: either way, doubt.
            work.delete()
            Log.w(TAG, "salvage of ${source.name} failed", failure)
            Outcome.Refused("could not be read as video: ${failure.message ?: failure.javaClass.simpleName}")
        }
    }

    /**
     * Whether the platform decodes a picture from [file]: the first key frame, as a bitmap. Any
     * failure is a no.
     */
    fun platformDecodesFrame(file: File): Boolean {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val frame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            (frame != null).also { frame?.recycle() }
        } catch (throwable: Throwable) {
            Log.w(TAG, "could not decode a frame of ${file.name}: ${throwable.message}")
            false
        } finally {
            runCatching { retriever.release() }
        }
    }

    private class Refusal(reason: String) : Exception(reason)

    private fun refuse(reason: String): Nothing = throw Refusal(reason)

    private fun salvageOrThrow(
        source: File,
        target: File,
        work: File,
        spec: Spec,
        donors: List<File>,
        freeBytes: (File) -> Long,
        validate: (File) -> Mp4Verdict,
        decodesFrame: (File) -> Boolean,
    ): Outcome.Salvaged {
        // ── What the recording was ────────────────────────────────────────────────────────
        if (spec.hasAudio) refuse("the clip has an audio track, and only video-only clips can be rebuilt")
        val codec = when (spec.codecMime) {
            AVC -> Codec.Avc
            HEVC -> Codec.Hevc
            else -> refuse("unknown codec '${spec.codecMime}'")
        }
        if (spec.frameRate !in 1..240) refuse("no usable frame rate (${spec.frameRate})")
        if (spec.widthPx !in 16..16_384 || spec.heightPx !in 16..16_384) {
            refuse("no usable frame size (${spec.widthPx}x${spec.heightPx})")
        }
        val rotation = ((spec.rotationDegrees % 360) + 360) % 360
        if (rotation % 90 != 0) refuse("unexpected rotation ${spec.rotationDegrees}")

        // ── Where it goes ─────────────────────────────────────────────────────────────────
        if (!source.isFile) refuse("source file is missing")
        if (target.exists()) refuse("${target.name} already exists")
        val dir = target.parentFile ?: refuse("no directory for ${target.name}")
        if (work.exists() && !work.delete()) refuse("a leftover ${work.name} could not be cleared")
        val sourceLength = source.length()
        if (freeBytes(dir) < sourceLength + FREE_SPACE_MARGIN_BYTES) {
            refuse("not enough free space to write a copy of $sourceLength bytes")
        }

        // ── Where the media is ────────────────────────────────────────────────────────────
        val boxes = Mp4Inspector.topLevelBoxes(source)
        if (boxes.firstOrNull()?.type != "ftyp") refuse("not an MP4 (no ftyp first)")
        if (Mp4Inspector.hasWholeIndex(boxes)) refuse("the file already has an index")
        val mdat = boxes.firstOrNull { it.type == "mdat" } ?: refuse("no media data")

        // Donors are read before the walk: an HEVC slice header cannot be read without its PPS.
        val donorEntries = donors.asSequence()
            .filter { it.isFile && it.absolutePath != source.absolutePath }
            .mapNotNull { donor ->
                runCatching { readVideoSampleEntry(donor) }
                    .onFailure { Log.w(TAG, "could not read donor ${donor.name}", it) }
                    .getOrNull()
                    ?.takeIf { it.codec == codec && it.width == spec.widthPx && it.height == spec.heightPx }
                    ?.let { donor.name to it }
            }
            .take(1)
            .toList()
        val donor = donorEntries.firstOrNull()

        val stream = RandomAccessFile(source, "r").use { raf ->
            val header = mdatHeader(raf, mdat, sourceLength)
            NalWalker(raf, codec, header, sourceLength, donor?.second?.hevcPpsExtraBits.orEmpty()).walk()
        }

        // ── Is the result worth having ────────────────────────────────────────────────────
        if (stream.sampleCount == 0) refuse("no whole frame was found")
        if (!stream.firstIsKey) refuse("the first frame is not a key frame")
        if (stream.sampleCount < spec.frameRate) refuse("only ${stream.sampleCount} frame(s), under a second of video")

        // ── Decoder configuration ─────────────────────────────────────────────────────────
        val borrowed = !(codec == Codec.Avc && stream.sps.isNotEmpty() && stream.pps.isNotEmpty())
        val (sampleEntry, configSource) = when {
            !borrowed -> avcSampleEntry(spec.widthPx, spec.heightPx, stream.sps, stream.pps) to "in-band parameter sets"
            donor != null -> donor.second.bytes to donor.first
            else -> refuse("no parameter sets in the media and no complete clip with the same settings to borrow them from")
        }

        // ── Write, check, move into place ─────────────────────────────────────────────────
        val timescale = spec.frameRate * 1_000
        val moov = movieBox(stream, sampleEntry, spec, rotation, timescale, sampleDelta = 1_000)
        writeSalvaged(source, work, stream, moov)

        val written = Mp4Inspector.topLevelBoxes(work)
        val writtenMdat = written.singleOrNull { it.type == "mdat" }
        val writtenMoov = written.singleOrNull { it.type == "moov" }
        if (written.firstOrNull()?.type != "ftyp" || writtenMdat == null || writtenMoov == null ||
            !writtenMdat.isWhole || !writtenMoov.isWhole ||
            writtenMdat.offset + writtenMdat.size != stream.dataEnd ||
            writtenMoov.offset + writtenMoov.size != work.length()
        ) {
            refuse("the rebuilt file did not have the structure that was written")
        }

        val durationMs = stream.sampleCount * 1_000L / spec.frameRate
        when (val verdict = validate(work)) {
            is Mp4Verdict.Playable -> {
                val metadata = verdict.metadata
                // A verdict from the file's own movie header proves only that the header is there;
                // the platform must have described the video track itself.
                if (metadata.width <= 0 || metadata.height <= 0) {
                    refuse("the media reader could not describe the rebuilt clip")
                }
                val sameSize = (metadata.width == spec.widthPx && metadata.height == spec.heightPx) ||
                    (metadata.width == spec.heightPx && metadata.height == spec.widthPx)
                if (!sameSize) refuse("the rebuilt clip reads as ${metadata.width}x${metadata.height}")
                if (abs(metadata.durationMs - durationMs) > maxOf(1_000L, durationMs / 20)) {
                    refuse("the rebuilt clip reads as ${metadata.durationMs} ms, not $durationMs ms")
                }
            }
            else -> refuse("the rebuilt clip is not playable: ${verdict.summary}")
        }
        // The stream's own parameter sets describe it by definition; a donor's only usually do.
        if (borrowed && !runCatching { decodesFrame(work) }.getOrDefault(false)) {
            refuse("the rebuilt clip could not be decoded with the borrowed configuration")
        }

        // Looked at again: the copy took seconds, the recorder may be running beside it, and a
        // rename replaces whatever has the name. The name was free above, but a live clip that
        // took it meanwhile would be overwritten.
        if (target.exists()) refuse("a file of that name appeared while the clip was being rebuilt")
        if (!work.renameTo(target)) refuse("could not move the rebuilt clip into place")
        return Outcome.Salvaged(
            file = target,
            frames = stream.sampleCount,
            keyFrames = stream.syncCount,
            durationMs = durationMs,
            sizeBytes = target.length(),
            droppedTailBytes = sourceLength - stream.dataEnd,
            configSource = configSource,
        )
    }

    // ── The media box ─────────────────────────────────────────────────────────────────────

    private data class MdatHeader(val offset: Long, val headerSize: Int, val payloadStart: Long, val declaredEnd: Long?)

    /**
     * Reads the media box header. The muxer only writes the final size at a clean stop, so a
     * truncated file may hold 0 ("to end of file"), a 64-bit placeholder, or a stale figure; the
     * size is trusted only to stop the walk where a recognisable box follows it.
     */
    private fun mdatHeader(raf: RandomAccessFile, mdat: Mp4Box, fileLength: Long): MdatHeader {
        raf.seek(mdat.offset)
        val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
        raf.skipBytes(4)
        val headerSize = if (size32 == 1L) 16 else 8
        val declared = when (size32) {
            0L -> null
            1L -> raf.readLong().takeIf { it > 16 }
            else -> size32.takeIf { it > 8 }
        }
        val declaredEnd = declared?.let { mdat.offset + it }?.takeIf { it < fileLength }
        return MdatHeader(mdat.offset, headerSize, mdat.offset + headerSize, declaredEnd)
    }

    // ── Walking the NAL units ─────────────────────────────────────────────────────────────

    private enum class Codec { Avc, Hevc }

    /** Frames found in the media: contiguous byte ranges of the source. */
    private class Stream(
        val mdat: MdatHeader,
        val offsets: LongArray,
        val sizes: IntArray,
        val sync: IntArray,
        val sampleCount: Int,
        val syncCount: Int,
        val sps: List<ByteArray>,
        val pps: List<ByteArray>,
    ) {
        /** End of the last whole frame: where the rebuilt media box ends. */
        val dataEnd: Long get() = offsets[sampleCount - 1] + sizes[sampleCount - 1]

        val firstIsKey: Boolean get() = syncCount > 0 && sync[0] == 0
    }

    private class NalWalker(
        private val raf: RandomAccessFile,
        private val codec: Codec,
        private val mdat: MdatHeader,
        private val fileLength: Long,
        donorPpsExtraBits: Map<Int, Int>,
    ) {
        private var offsets = LongArray(1_024)
        private var sizes = IntArray(1_024)
        private var sync = IntArray(64)
        private var count = 0
        private var syncCount = 0
        private val sps = mutableListOf<ByteArray>()
        private val pps = mutableListOf<ByteArray>()
        private val ppsExtraBits = HashMap(donorPpsExtraBits)

        // The frame being assembled.
        private var auStart = -1L
        private var auEnd = -1L
        private var auHasSlice = false
        private var auIsKey = false

        private val head = ByteArray(SLICE_HEADER_BYTES)

        fun walk(): Stream {
            var position = mdat.payloadStart
            val limit = fileLength
            var endedOnBoxBoundary = false
            while (true) {
                if (position == mdat.declaredEnd && boxFollows(position)) {
                    // The muxer's final size, with the start of its index after it (the file was
                    // cut while the index was being written): the media ends exactly here.
                    endedOnBoxBoundary = true
                    break
                }
                if (position >= limit) break
                if (limit - position < 4) break // torn inside a length field
                raf.seek(position)
                val length = raf.readInt().toLong() and 0xFFFFFFFFL
                if (length == 0L) {
                    // A file system can leave the unwritten end of a file as zeros after a power
                    // loss. Zeros to the end are that; a zero length followed by data is not.
                    if (zerosToEnd(position)) break
                    refuse("a zero NAL length at byte $position inside the media")
                }
                if (length > MAX_NAL_BYTES) refuse("an implausible NAL length $length at byte $position")
                if (position + 4 + length > limit) break // the last unit was torn by the cut
                val read = minOf(length.toInt(), head.size)
                raf.readFully(head, 0, read)
                onNal(position, 4 + length, head, read)
                position += 4 + length
            }
            // A frame still open when the media stopped cannot be known to be whole -- another
            // slice may have been on its way -- so it is left out, unless the muxer itself
            // closed the media box right after it.
            if (endedOnBoxBoundary) closeFrame()
            return Stream(mdat, offsets, sizes, sync, count, syncCount, sps.toList(), pps.toList())
        }

        private fun boxFollows(position: Long): Boolean {
            if (position + 8 > fileLength) return false
            raf.seek(position + 4)
            val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
            return type in BOX_TYPES_AFTER_MEDIA
        }

        private fun zerosToEnd(from: Long): Boolean {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            raf.seek(from)
            var remaining = fileLength - from
            while (remaining > 0) {
                val n = raf.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (n <= 0) return false
                for (i in 0 until n) if (buffer[i] != 0.toByte()) return false
                remaining -= n
            }
            return true
        }

        private fun onNal(offset: Long, totalBytes: Long, head: ByteArray, headBytes: Int) =
            when (codec) {
                Codec.Avc -> onAvcNal(offset, totalBytes, head, headBytes)
                Codec.Hevc -> onHevcNal(offset, totalBytes, head, headBytes)
            }

        private fun onAvcNal(offset: Long, totalBytes: Long, head: ByteArray, headBytes: Int) {
            val header = head[0].toInt() and 0xFF
            if (header and 0x80 != 0) refuse("forbidden bit set in a NAL header at byte $offset")
            when (val type = header and 0x1F) {
                1, 5 -> {
                    val bits = BitReader(unescape(head, 1, headBytes))
                    val firstMb = bits.ue()
                    val sliceType = bits.ue()
                    if (sliceType > 9) refuse("unreadable slice type at byte $offset")
                    when (sliceType % 5) {
                        1 -> refuse("the clip uses B frames; its frame timing cannot be rebuilt")
                        3, 4 -> refuse("the clip uses SP/SI slices")
                    }
                    if (firstMb == 0 && auHasSlice) closeFrame()
                    append(offset, totalBytes)
                    auHasSlice = true
                    if (type == 5) auIsKey = true
                }
                6, 9 -> startsFrame(offset, totalBytes)
                7 -> {
                    collect(sps, offset, totalBytes)
                    startsFrame(offset, totalBytes)
                }
                8 -> {
                    collect(pps, offset, totalBytes)
                    startsFrame(offset, totalBytes)
                }
                10, 11, 12 -> append(offset, totalBytes)
                else -> refuse("NAL unit type $type at byte $offset is not one a camera encoder writes")
            }
        }

        private fun onHevcNal(offset: Long, totalBytes: Long, head: ByteArray, headBytes: Int) {
            if (headBytes < 3) refuse("a NAL unit too short to hold a header at byte $offset")
            val b0 = head[0].toInt() and 0xFF
            val b1 = head[1].toInt() and 0xFF
            if (b0 and 0x80 != 0) refuse("forbidden bit set in a NAL header at byte $offset")
            val type = (b0 shr 1) and 0x3F
            val layer = ((b0 and 1) shl 5) or (b1 shr 3)
            if (layer != 0 || b1 and 7 == 0) refuse("a layered or malformed NAL header at byte $offset")
            when (type) {
                in 0..5, in 16..21 -> {
                    val bits = BitReader(unescape(head, 2, headBytes))
                    val firstInPicture = bits.u(1) == 1
                    if (firstInPicture) {
                        if (type in 16..23) bits.u(1) // no_output_of_prior_pics_flag
                        val ppsId = bits.ue()
                        val extra = ppsExtraBits[ppsId]
                            ?: refuse("a slice refers to parameter set $ppsId, which neither the media nor a donor holds")
                        bits.u(extra)
                        val sliceType = bits.ue()
                        if (sliceType == 0) refuse("the clip uses B slices; its frame timing cannot be rebuilt")
                        if (sliceType > 2) refuse("unreadable slice type at byte $offset")
                        if (auHasSlice) closeFrame()
                    }
                    append(offset, totalBytes)
                    auHasSlice = true
                    if (type in 16..21) auIsKey = true
                }
                in 6..9 -> refuse("the clip has leading pictures, so frames are reordered")
                32, 33, 35, 39 -> startsFrame(offset, totalBytes)
                34 -> {
                    val bits = BitReader(unescape(head, 2, headBytes))
                    val ppsId = bits.ue()
                    bits.ue() // seq_parameter_set_id
                    bits.u(1) // dependent_slice_segments_enabled_flag
                    bits.u(1) // output_flag_present_flag
                    ppsExtraBits[ppsId] = bits.u(3)
                    startsFrame(offset, totalBytes)
                }
                36, 37, 38, 40 -> append(offset, totalBytes)
                else -> refuse("NAL unit type $type at byte $offset is not one a camera encoder writes")
            }
        }

        /** A unit that, after a slice, begins the next frame. */
        private fun startsFrame(offset: Long, totalBytes: Long) {
            if (auHasSlice) closeFrame()
            append(offset, totalBytes)
        }

        private fun append(offset: Long, totalBytes: Long) {
            if (auStart < 0) auStart = offset
            if (offset != auEnd && auEnd >= 0) refuse("internal: frame bytes not contiguous at $offset")
            auEnd = offset + totalBytes
            if (auEnd - auStart > MAX_SAMPLE_BYTES) refuse("a frame larger than $MAX_SAMPLE_BYTES bytes")
        }

        private fun closeFrame() {
            if (auStart >= 0 && auHasSlice) {
                if (count == MAX_SAMPLES) refuse("more than $MAX_SAMPLES frames")
                if (count == offsets.size) {
                    offsets = offsets.copyOf(count * 2)
                    sizes = sizes.copyOf(count * 2)
                }
                offsets[count] = auStart
                sizes[count] = (auEnd - auStart).toInt()
                if (auIsKey) {
                    if (syncCount == sync.size) sync = sync.copyOf(syncCount * 2)
                    sync[syncCount++] = count
                }
                count++
            }
            auStart = -1L
            auEnd = -1L
            auHasSlice = false
            auIsKey = false
        }

        /** Keeps a distinct parameter set, read whole; the slice head buffer is too short for it. */
        private fun collect(into: MutableList<ByteArray>, offset: Long, totalBytes: Long) {
            val length = totalBytes - 4
            if (length > MAX_PARAMETER_SET_BYTES) refuse("a parameter set of $length bytes")
            val bytes = ByteArray(length.toInt())
            val resume = raf.filePointer
            raf.seek(offset + 4)
            raf.readFully(bytes)
            raf.seek(resume)
            if (into.none { it.contentEquals(bytes) }) {
                if (into.size == MAX_PARAMETER_SETS) refuse("more than $MAX_PARAMETER_SETS distinct parameter sets")
                into += bytes
            }
        }
    }

    /** Box types the muxer writes after the media, which make a declared media size believable. */
    private val BOX_TYPES_AFTER_MEDIA = setOf("moov", "free", "skip", "udta", "meta", "uuid")

    // ── Bit-level reading of NAL payloads ─────────────────────────────────────────────────

    /** Removes emulation-prevention bytes (`00 00 03` → `00 00`) from `bytes[from, to)`. */
    internal fun unescape(bytes: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArrayOutputStream(maxOf(0, to - from))
        var zeros = 0
        for (i in from until to) {
            val b = bytes[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    /** Reads bits and Exp-Golomb codes; running off the end is an exception, which means doubt. */
    internal class BitReader(private val data: ByteArray) {
        private var bit = 0

        fun u(n: Int): Int {
            require(n in 0..31)
            var value = 0
            repeat(n) {
                if (bit >= data.size * 8) throw Refusal("a header ends before its fields do")
                value = (value shl 1) or ((data[bit ushr 3].toInt() ushr (7 - (bit and 7))) and 1)
                bit++
            }
            return value
        }

        fun ue(): Int {
            var zeros = 0
            while (u(1) == 0) {
                if (++zeros > 30) throw Refusal("an Exp-Golomb code longer than a header field can be")
            }
            return ((1 shl zeros) - 1) + u(zeros)
        }
    }

    // ── Donor: the sample entry of a complete clip ────────────────────────────────────────

    private class SampleEntry(
        val codec: Codec,
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        /** HEVC only: for each PPS id, how many extra slice-header bits it declares. */
        val hevcPpsExtraBits: Map<Int, Int>,
    )

    /**
     * The video track's sample description from [file]'s index -- the whole `avc1`/`hvc1` box,
     * decoder configuration included -- or null when it has none this class can use.
     */
    private fun readVideoSampleEntry(file: File): SampleEntry? = RandomAccessFile(file, "r").use { raf ->
        val boxes = Mp4Inspector.topLevelBoxes(file)
        val moov = boxes.firstOrNull { it.type == "moov" && it.isWhole } ?: return null
        if (moov.size > MAX_MOOV_BYTES) return null
        for (trak in children(raf, moov).filter { it.type == "trak" }) {
            val mdia = children(raf, trak).firstOrNull { it.type == "mdia" } ?: continue
            val mdiaChildren = children(raf, mdia)
            val hdlr = mdiaChildren.firstOrNull { it.type == "hdlr" } ?: continue
            raf.seek(payloadOf(raf, hdlr) + 8) // version/flags, pre_defined
            val handler = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
            if (handler != "vide") continue
            val minf = mdiaChildren.firstOrNull { it.type == "minf" } ?: continue
            val stbl = children(raf, minf).firstOrNull { it.type == "stbl" } ?: continue
            val stsd = children(raf, stbl).firstOrNull { it.type == "stsd" } ?: continue
            if (stsd.size > MAX_STSD_BYTES) return null
            raf.seek(payloadOf(raf, stsd))
            raf.skipBytes(4) // version/flags
            if (raf.readInt() < 1) return null
            val entrySize = raf.readInt().toLong() and 0xFFFFFFFFL
            val entryStart = raf.filePointer - 4
            if (entrySize < 86 || entryStart + entrySize > stsd.offset + stsd.size) return null
            val entry = ByteArray(entrySize.toInt())
            raf.seek(entryStart)
            raf.readFully(entry)
            return parseSampleEntry(entry)
        }
        null
    }

    private fun parseSampleEntry(entry: ByteArray): SampleEntry? {
        val type = String(entry, 4, 4, Charsets.US_ASCII)
        val codec = when (type) {
            "avc1", "avc3" -> Codec.Avc
            "hvc1", "hev1" -> Codec.Hevc
            else -> return null
        }
        val width = u16(entry, 32)
        val height = u16(entry, 34)
        // Configuration boxes follow the 78-byte visual sample entry body.
        var offset = 86
        var guard = 0
        while (offset + 8 <= entry.size && guard++ < MAX_CHILD_BOXES) {
            val size = u32(entry, offset)
            if (size < 8 || offset + size > entry.size) return null
            val boxType = String(entry, offset + 4, 4, Charsets.US_ASCII)
            val payload = offset + 8
            val end = (offset + size).toInt()
            if (codec == Codec.Avc && boxType == "avcC") {
                if (end - payload < 7) return null
                if (entry[payload + 4].toInt() and 3 != 3) return null // 4-byte NAL lengths only
                return SampleEntry(codec, entry, width, height, emptyMap())
            }
            if (codec == Codec.Hevc && boxType == "hvcC") {
                if (end - payload < 23) return null
                if (entry[payload + 21].toInt() and 3 != 3) return null
                val extraBits = HashMap<Int, Int>()
                var p = payload + 23
                val arrays = entry[payload + 22].toInt() and 0xFF
                repeat(arrays) {
                    if (p + 3 > end) return null
                    val nalType = entry[p].toInt() and 0x3F
                    val nalus = u16(entry, p + 1)
                    p += 3
                    repeat(nalus) {
                        if (p + 2 > end) return null
                        val length = u16(entry, p)
                        p += 2
                        if (p + length > end) return null
                        if (nalType == 34 && length > 2) {
                            val bits = BitReader(unescape(entry, p + 2, p + length))
                            val ppsId = bits.ue()
                            bits.ue()
                            bits.u(2)
                            extraBits[ppsId] = bits.u(3)
                        }
                        p += length
                    }
                }
                return SampleEntry(codec, entry, width, height, extraBits)
            }
            offset = end
        }
        return null
    }

    private fun payloadOf(raf: RandomAccessFile, box: Mp4Box): Long {
        raf.seek(box.offset)
        return box.offset + if ((raf.readInt().toLong() and 0xFFFFFFFFL) == 1L) 16 else 8
    }

    /** The child boxes of [parent], bounded, and only those that fit inside it. */
    private fun children(raf: RandomAccessFile, parent: Mp4Box): List<Mp4Box> {
        val end = parent.offset + parent.size
        var offset = payloadOf(raf, parent)
        val found = mutableListOf<Mp4Box>()
        while (offset + 8 <= end && found.size < MAX_CHILD_BOXES) {
            raf.seek(offset)
            val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = ByteArray(4).also { raf.readFully(it) }.toString(Charsets.US_ASCII)
            val (size, header) = when (size32) {
                1L -> raf.readLong() to 16L
                0L -> (end - offset) to 8L
                else -> size32 to 8L
            }
            if (size < header || offset + size > end) break
            found += Mp4Box(type, offset, size)
            offset += size
        }
        return found
    }

    // ── Writing ───────────────────────────────────────────────────────────────────────────

    /**
     * Copies the source up to the end of its last whole frame, with the media box's size made
     * true, then appends [moov], and syncs it. The frames keep their byte offsets, so the index
     * can point at them where they were found.
     */
    private fun writeSalvaged(source: File, work: File, stream: Stream, moov: ByteArray) {
        val mdatSize = stream.dataEnd - stream.mdat.offset
        if (stream.mdat.headerSize == 8 && mdatSize > 0xFFFFFFFFL) refuse("media too large for its 32-bit box header")
        RandomAccessFile(source, "r").use { input ->
            FileOutputStream(work).use { output ->
                val buffer = ByteArray(COPY_BUFFER_BYTES)
                var copied = 0L
                while (copied < stream.dataEnd) {
                    val n = input.read(buffer, 0, minOf(buffer.size.toLong(), stream.dataEnd - copied).toInt())
                    if (n <= 0) refuse("the source ended while it was being copied")
                    // Patch the media box's size field when it passes through the buffer.
                    patchMdatSize(buffer, n, copied, stream.mdat, mdatSize)
                    output.write(buffer, 0, n)
                    copied += n
                }
                output.write(moov)
                output.flush()
                output.fd.sync()
            }
        }
    }

    private fun patchMdatSize(buffer: ByteArray, n: Int, bufferStart: Long, mdat: MdatHeader, mdatSize: Long) {
        val field = if (mdat.headerSize == 16) {
            ByteArray(4).also { writeU32(it, 0, 1L) } + "mdat".toByteArray(Charsets.US_ASCII) + ByteArray(8).also {
                writeU32(it, 0, mdatSize ushr 32)
                writeU32(it, 4, mdatSize and 0xFFFFFFFFL)
            }
        } else {
            ByteArray(4).also { writeU32(it, 0, mdatSize) } + "mdat".toByteArray(Charsets.US_ASCII)
        }
        for (i in field.indices) {
            val at = mdat.offset + i - bufferStart
            if (at in 0 until n) buffer[at.toInt()] = field[i]
        }
    }

    /** The H.264 sample entry for parameter sets found in the media. */
    private fun avcSampleEntry(width: Int, height: Int, sps: List<ByteArray>, pps: List<ByteArray>): ByteArray {
        val first = sps.first()
        if (first.size < 4) refuse("an SPS too short to state its profile")
        val avcC = Bytes().apply {
            u8(1)
            u8(first[1].toInt() and 0xFF) // profile_idc
            u8(first[2].toInt() and 0xFF) // constraint flags
            u8(first[3].toInt() and 0xFF) // level_idc
            u8(0xFF) // 4-byte NAL lengths
            u8(0xE0 or sps.size)
            sps.forEach { u16(it.size); bytes(it) }
            u8(pps.size)
            pps.forEach { u16(it.size); bytes(it) }
        }
        return box("avc1") {
            zeros(6)
            u16(1) // data_reference_index
            zeros(16)
            u16(width)
            u16(height)
            u32(0x00480000) // 72 dpi
            u32(0x00480000)
            u32(0)
            u16(1) // frame_count
            zeros(32) // compressor name
            u16(0x0018) // depth
            u16(0xFFFF) // pre_defined = -1
            bytes(box("avcC", avcC))
        }
    }

    /** A minimal single-track index: one video track, one sample per chunk, constant frame rate. */
    private fun movieBox(stream: Stream, sampleEntry: ByteArray, spec: Spec, rotation: Int, timescale: Int, sampleDelta: Int): ByteArray {
        val n = stream.sampleCount
        val mediaDuration = n.toLong() * sampleDelta
        val movieDurationMs = n.toLong() * 1_000L / spec.frameRate
        if (mediaDuration > 0xFFFFFFFFL) refuse("too long for a 32-bit duration")
        val matrix = when (rotation) {
            90 -> intArrayOf(0, 0x10000, 0, -0x10000, 0, 0, 0, 0, 0x40000000)
            180 -> intArrayOf(-0x10000, 0, 0, 0, -0x10000, 0, 0, 0, 0x40000000)
            270 -> intArrayOf(0, -0x10000, 0, 0x10000, 0, 0, 0, 0, 0x40000000)
            else -> intArrayOf(0x10000, 0, 0, 0, 0x10000, 0, 0, 0, 0x40000000)
        }
        val needs64 = stream.offsets[n - 1] > 0xFFFFFFFFL

        val mvhd = box("mvhd") {
            u32(0) // version 0, flags
            u32(0); u32(0) // creation, modification
            u32(1_000) // timescale: milliseconds
            u32(movieDurationMs)
            u32(0x00010000) // rate 1.0
            u16(0x0100) // volume 1.0
            zeros(10)
            matrix(IntArray(9).also { it[0] = 0x10000; it[4] = 0x10000; it[8] = 0x40000000 })
            zeros(24)
            u32(2) // next_track_ID
        }
        val tkhd = box("tkhd") {
            u32(0x000003) // version 0, enabled | in movie
            u32(0); u32(0)
            u32(1) // track_ID
            u32(0)
            u32(movieDurationMs)
            zeros(8)
            u16(0); u16(0); u16(0); u16(0) // layer, alternate group, volume, reserved
            matrix(matrix)
            u32(spec.widthPx.toLong() shl 16)
            u32(spec.heightPx.toLong() shl 16)
        }
        val mdhd = box("mdhd") {
            u32(0)
            u32(0); u32(0)
            u32(timescale.toLong())
            u32(mediaDuration)
            u16(0x55C4) // "und"
            u16(0)
        }
        val hdlr = box("hdlr") {
            u32(0); u32(0)
            bytes("vide".toByteArray(Charsets.US_ASCII))
            zeros(12)
            bytes("VideoHandle".toByteArray(Charsets.US_ASCII)); u8(0)
        }
        val vmhd = box("vmhd") { u32(1); zeros(8) }
        val dinf = box("dinf") { bytes(box("dref") { u32(0); u32(1); bytes(box("url ") { u32(1) }) }) }
        val stsd = box("stsd") { u32(0); u32(1); bytes(sampleEntry) }
        val stts = box("stts") { u32(0); u32(1); u32(n.toLong()); u32(sampleDelta.toLong()) }
        val stss = box("stss") {
            u32(0)
            u32(stream.syncCount.toLong())
            for (i in 0 until stream.syncCount) u32(stream.sync[i] + 1L)
        }
        val stsc = box("stsc") { u32(0); u32(1); u32(1); u32(1); u32(1) }
        val stsz = box("stsz") {
            u32(0); u32(0)
            u32(n.toLong())
            for (i in 0 until n) u32(stream.sizes[i].toLong())
        }
        val stco = if (needs64) {
            box("co64") {
                u32(0); u32(n.toLong())
                for (i in 0 until n) { u32(stream.offsets[i] ushr 32); u32(stream.offsets[i] and 0xFFFFFFFFL) }
            }
        } else {
            box("stco") {
                u32(0); u32(n.toLong())
                for (i in 0 until n) u32(stream.offsets[i])
            }
        }
        val stbl = box("stbl") { bytes(stsd); bytes(stts); bytes(stss); bytes(stsc); bytes(stsz); bytes(stco) }
        val minf = box("minf") { bytes(vmhd); bytes(dinf); bytes(stbl) }
        val mdia = box("mdia") { bytes(mdhd); bytes(hdlr); bytes(minf) }
        val trak = box("trak") { bytes(tkhd); bytes(mdia) }
        return box("moov") { bytes(mvhd); bytes(trak) }
    }

    private class Bytes : ByteArrayOutputStream() {
        fun u8(v: Int) = write(v and 0xFF)
        fun u16(v: Int) { write((v ushr 8) and 0xFF); write(v and 0xFF) }
        fun u32(v: Long) { u16(((v ushr 16) and 0xFFFF).toInt()); u16((v and 0xFFFF).toInt()) }
        fun zeros(n: Int) = write(ByteArray(n))
        fun bytes(b: ByteArray) = write(b)
        fun matrix(m: IntArray) = m.forEach { u32(it.toLong() and 0xFFFFFFFFL) }
    }

    private fun box(type: String, payload: Bytes): ByteArray = box(type) { bytes(payload.toByteArray()) }

    private fun box(type: String, fill: Bytes.() -> Unit): ByteArray {
        val payload = Bytes().apply(fill).toByteArray()
        val size = 8L + payload.size
        return Bytes().apply {
            u32(size)
            bytes(type.toByteArray(Charsets.US_ASCII))
            bytes(payload)
        }.toByteArray()
    }

    private fun u16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

    private fun u32(b: ByteArray, at: Int): Long =
        ((u16(b, at).toLong()) shl 16) or u16(b, at + 2).toLong()

    private fun writeU32(b: ByteArray, at: Int, v: Long) {
        b[at] = (v ushr 24).toByte(); b[at + 1] = (v ushr 16).toByte(); b[at + 2] = (v ushr 8).toByte(); b[at + 3] = v.toByte()
    }

    private const val TAG = "RoadguardSalvage"
}
