package io.github.tunlezah.roadguard.storage

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [Mp4Salvage] against a real H.264 clip and against hand-made streams for every refusal.
 *
 * The fixture, `salvage/h264_160x120_15fps.mp4`, is a 4-second, 60-frame clip made with
 * `ffmpeg -f lavfi -i testsrc=size=160x120:rate=15 -t 4 -c:v libx264 -bf 0 -g 15 -pix_fmt yuv420p
 * -b:v 160k -x264-params slices=2` -- a real encoder's output, two slices per frame so frame
 * grouping is exercised, but not a file written by a phone's muxer. Each test cuts it the way a
 * kill or a power loss would and salvages the result. The fixture's own index is the ground truth:
 * a salvaged clip must describe exactly the same frames -- same byte offsets, same sizes, same key
 * frames -- for as many frames as it kept. That decoding those frames gives the original pictures
 * was checked with ffmpeg in the build container; these tests need no ffmpeg.
 *
 * The final platform check ([Mp4Inspector.inspect] on a phone) is replaced here by a reader of the
 * written index, since a JVM has no media reader; the platform's decode of a frame, asked for a
 * clip rebuilt with a donor's configuration, by a stand-in that says yes unless a test says no.
 */
class Mp4SalvageTest {

    @get:Rule val folder = TemporaryFolder()

    private val whole: ByteArray by lazy {
        javaClass.classLoader!!.getResourceAsStream("salvage/h264_160x120_15fps.mp4")!!.use { it.readBytes() }
    }
    private val wholeTables by lazy { Tables.of(whole) }
    private val moovOffset by lazy { topLevel(whole).first { it.first == "moov" }.second }
    private val mdatOffset by lazy { topLevel(whole).first { it.first == "mdat" }.second }

    private val spec = Mp4Salvage.Spec(
        codecMime = "video/avc",
        widthPx = 160,
        heightPx = 120,
        frameRate = 15,
        rotationDegrees = 0,
        hasAudio = false,
    )

    // ── Salvaged ─────────────────────────────────────────────────────────────────────────

    @Test
    fun `a clip cut before its index is rebuilt frame for frame from a donor`() {
        // The media box size left as a placeholder far larger than the file, as a muxer that was
        // never stopped leaves it.
        val source = write("cut.mp4", withMdatSize(whole.copyOf(moovOffset.toInt()), 0x3F3F3F3FL))

        val outcome = salvage(source, donors = listOf(donor()))

        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged
        // The last frame is left out: nothing in the media says another slice was not coming.
        assertThat(salvaged.frames).isEqualTo(59)
        assertThat(salvaged.keyFrames).isEqualTo(4)
        assertThat(salvaged.durationMs).isEqualTo(59 * 1_000L / 15)
        assertThat(salvaged.configSource).isEqualTo("donor.mp4")
        assertMatchesOriginal(salvaged.file, frames = 59)
        assertThat(source.readBytes()).isEqualTo(withMdatSize(whole.copyOf(moovOffset.toInt()), 0x3F3F3F3FL))
        assertThat(Mp4Salvage.workFileFor(salvaged.file).exists()).isFalse()
    }

    @Test
    fun `a media box of size zero, meaning to the end of the file, is salvaged the same way`() {
        val source = write("cut.mp4", withMdatSize(whole.copyOf(moovOffset.toInt()), 0L))

        val outcome = salvage(source, donors = listOf(donor()))
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Salvaged::class.java)
        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.frames).isEqualTo(59)
        assertMatchesOriginal(salvaged.file, frames = 59)
    }

    @Test
    fun `a 64-bit size placeholder of zero is salvaged the same way`() {
        // ftyp(32) free(8) mdat(8) becomes ftyp(32) mdat with a 16-byte header: the media starts
        // at the same byte, as with a muxer that reserves a 64-bit size.
        val bytes = whole.copyOf(moovOffset.toInt())
        val header = u32(1) + "mdat".toByteArray(Charsets.US_ASCII) + ByteArray(8)
        header.copyInto(bytes, destinationOffset = 32)
        val source = write("cut64.mp4", bytes)

        val outcome = salvage(source, donors = listOf(donor()))
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Salvaged::class.java)
        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.frames).isEqualTo(59)
        assertMatchesOriginal(salvaged.file, frames = 59)
    }

    @Test
    fun `a file cut while its index was being written keeps every frame`() {
        // The muxer wrote the media's final size, then died part-way through the index.
        val source = write("partial.mp4", whole.copyOf(moovOffset.toInt() + 300))

        val outcome = salvage(source, donors = listOf(donor()))
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Salvaged::class.java)
        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.frames).isEqualTo(60)
        assertThat(salvaged.droppedTailBytes).isEqualTo(300L)
        assertMatchesOriginal(salvaged.file, frames = 60)
    }

    @Test
    fun `a unit torn by the cut is left out with the frame it belonged to`() {
        // Cut in the middle of frame 40: frames 0-39 survive.
        val frame40 = wholeTables.offsets[40]
        val source = write("torn.mp4", withMdatSize(whole.copyOf((frame40 + wholeTables.sizes[40] / 2).toInt()), 0L))

        val outcome = salvage(source, donors = listOf(donor()))
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Salvaged::class.java)
        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.frames).isEqualTo(40)
        assertMatchesOriginal(salvaged.file, frames = 40)
    }

    @Test
    fun `zeros a file system left at the end of the file are not media`() {
        val source = write("zeros.mp4", withMdatSize(whole.copyOf(moovOffset.toInt()), 0L) + ByteArray(20_000))

        val outcome = salvage(source, donors = listOf(donor()))
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Salvaged::class.java)
        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.frames).isEqualTo(59)
        assertMatchesOriginal(salvaged.file, frames = 59)
    }

    @Test
    fun `parameter sets in the media are used when there is no donor`() {
        val (sps, pps) = avcParameterSets(whole)
        val media = whole.copyOfRange((mdatOffset + 8).toInt(), moovOffset.toInt())
        val inBand = nal(sps) + nal(pps)
        val bytes = whole.copyOf((mdatOffset + 8).toInt()) + inBand + media
        val source = write("inband.mp4", withMdatSize(bytes, 0L))

        // The stream's own parameter sets describe it: no decode is asked for.
        val salvaged = salvage(
            source,
            donors = emptyList(),
            decodesFrame = { error("a clip rebuilt from its own parameter sets is not decoded") },
        ) as Mp4Salvage.Outcome.Salvaged

        assertThat(salvaged.configSource).isEqualTo("in-band parameter sets")
        assertThat(salvaged.frames).isEqualTo(59)
        val tables = Tables.of(salvaged.file.readBytes())
        // The parameter sets belong to the first frame; every later frame is where it was, shifted.
        assertThat(tables.sizes[0]).isEqualTo(wholeTables.sizes[0] + inBand.size)
        assertThat(tables.sizes.drop(1)).isEqualTo(wholeTables.sizes.subList(1, 59))
        assertThat(tables.sync).isEqualTo(wholeTables.sync.filter { it <= 59 })
        val entry = tables.sampleEntry
        assertThat(String(entry, 4, 4, Charsets.US_ASCII)).isEqualTo("avc1")
        assertThat(indexOf(entry, sps)).isAtLeast(0)
        assertThat(indexOf(entry, pps)).isAtLeast(0)
    }

    // ── Refused ──────────────────────────────────────────────────────────────────────────

    @Test
    fun `a clip with sound is refused`() =
        assertRefused(cut(), spec.copy(hasAudio = true), "audio")

    @Test
    fun `an unknown codec is refused`() =
        assertRefused(cut(), spec.copy(codecMime = "video/x-vnd.on2.vp8"), "unknown codec")

    @Test
    fun `no parameter sets and no donor is refused`() =
        assertRefused(cut(), spec, "no parameter sets", donors = emptyList())

    @Test
    fun `a donor recorded at another frame size is not used`() =
        assertRefused(cut(), spec.copy(widthPx = 320, heightPx = 240), "no parameter sets")

    @Test
    fun `under a second of video is refused`() {
        val source = write("short.mp4", withMdatSize(whole.copyOf(wholeTables.offsets[10].toInt()), 0L))
        assertRefused(source, spec, "under a second")
    }

    @Test
    fun `bytes that are not length-prefixed units are refused`() {
        val random = java.util.Random(7)
        val garbage = ByteArray(64 * 1024).also(random::nextBytes)
        val source = write("garbage.mp4", whole.copyOf((mdatOffset + 8).toInt()) + garbage)
        val outcome = salvage(withMdatSize(source, 0L), donors = listOf(donor()))
        assertThat(outcome).isInstanceOf(Mp4Salvage.Outcome.Refused::class.java)
    }

    @Test
    fun `a zero length followed by more data is refused`() {
        val split = wholeTables.offsets[20].toInt()
        val bytes = whole.copyOf(split) + ByteArray(4) + whole.copyOfRange(split, moovOffset.toInt())
        assertRefused(write("zero.mp4", withMdatSize(bytes, 0L)), spec, "zero NAL length")
    }

    @Test
    fun `an implausible unit length is refused, never allocated`() {
        val split = wholeTables.offsets[20].toInt()
        val bytes = whole.copyOf(split) + u32(0x7FFFFFF0L) + ByteArray(64)
        assertRefused(write("huge.mp4", withMdatSize(bytes, 0L)), spec, "implausible NAL length")
    }

    @Test
    fun `B frames are refused`() {
        // An IDR slice (I) and then a B slice. Slice headers: first_mb_in_slice = 0 ("1"), then
        // slice_type as Exp-Golomb: 7 (I, all slices) = "0001000", 1 (B) = "010".
        val idr = byteArrayOf(0x65, 0x88.toByte()) + ByteArray(200) { 0x55 }
        val b = byteArrayOf(0x01, 0xA0.toByte()) + ByteArray(200) { 0x55 }
        val media = nal(idr) + nal(b) + nal(idr)
        val source = write("b.mp4", withMdatSize(whole.copyOf((mdatOffset + 8).toInt()) + media, 0L))
        assertRefused(source, spec, "B frames")
    }

    @Test
    fun `too little free space is refused`() {
        val source = cut()
        val outcome = salvage(source, donors = listOf(donor()), freeBytes = { source.length() + Mp4Salvage.FREE_SPACE_MARGIN_BYTES - 1 })
        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason).contains("free space")
    }

    @Test
    fun `a result the final check does not accept is refused and nothing is left behind`() {
        val source = cut()
        val before = source.readBytes()
        val target = File(folder.root, "out/rebuilt.mp4")

        val outcome = salvage(source, target = target, donors = listOf(donor()), validate = { Mp4Verdict.NotMp4 })

        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason).contains("not playable")
        assertThat(target.exists()).isFalse()
        assertThat(Mp4Salvage.workFileFor(target).exists()).isFalse()
        assertThat(source.readBytes()).isEqualTo(before)
    }

    @Test
    fun `a clip rebuilt with a donor's configuration that decodes no frame is refused and nothing is left behind`() {
        val source = cut()
        val before = source.readBytes()
        val target = File(folder.root, "out/rebuilt.mp4")
        var asked = 0

        val outcome = salvage(source, target = target, donors = listOf(donor()), decodesFrame = { asked++; false })

        assertThat(asked).isEqualTo(1)
        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason)
            .isEqualTo("the rebuilt clip could not be decoded with the borrowed configuration")
        assertThat(target.exists()).isFalse()
        assertThat(Mp4Salvage.workFileFor(target).exists()).isFalse()
        assertThat(source.readBytes()).isEqualTo(before)
    }

    @Test
    fun `a decoder that fails outright refuses a clip rebuilt with a donor's configuration`() {
        val target = File(folder.root, "out/rebuilt.mp4")

        val outcome = salvage(cut(), target = target, donors = listOf(donor()), decodesFrame = { throw IllegalStateException("codec") })

        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason).contains("borrowed configuration")
        assertThat(target.exists()).isFalse()
        assertThat(Mp4Salvage.workFileFor(target).exists()).isFalse()
    }

    @Test
    fun `a clip rebuilt with a donor's configuration that decodes a frame is salvaged`() {
        val decoded = mutableListOf<File>()

        val outcome = salvage(cut(), donors = listOf(donor()), decodesFrame = { decoded += it; true })

        val salvaged = outcome as Mp4Salvage.Outcome.Salvaged
        assertThat(salvaged.configSource).isEqualTo("donor.mp4")
        // Decoded before it was moved into place: the unchecked copy, not the target.
        assertThat(decoded).containsExactly(Mp4Salvage.workFileFor(salvaged.file))
        assertMatchesOriginal(salvaged.file, frames = 59)
    }

    @Test
    fun `a check that reads another frame size is refused`() {
        val outcome = salvage(
            cut(),
            donors = listOf(donor()),
            validate = { Mp4Verdict.Playable(Mp4Metadata.unknown().copy(durationMs = 3_933, width = 320, height = 240)) },
        )
        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason).contains("320x240")
    }

    @Test
    fun `an existing file at the target is never overwritten`() {
        val target = File(folder.root, "out/rebuilt.mp4").apply { parentFile!!.mkdirs(); writeText("keep me") }
        assertRefused(cut(), spec, "already exists", target = target)
        assertThat(target.readText()).isEqualTo("keep me")
    }

    @Test
    fun `a file that takes the target name while the clip is rebuilt is never overwritten`() {
        val source = cut()
        val before = source.readBytes()
        val target = File(folder.root, "out/rebuilt.mp4")

        // The final check runs after the copy is written and before it is moved into place: the
        // moment a live clip taking the same name would be overwritten.
        val outcome = salvage(
            source,
            target = target,
            validate = { work -> target.writeText("live clip"); readBack(work) },
        )

        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason)
            .isEqualTo("a file of that name appeared while the clip was being rebuilt")
        assertThat(target.readText()).isEqualTo("live clip")
        assertThat(Mp4Salvage.workFileFor(target).exists()).isFalse()
        assertThat(source.readBytes()).isEqualTo(before)
    }

    @Test
    fun `a file that still has its index is not touched`() =
        assertRefused(write("whole.mp4", whole), spec, "already has an index")

    // ── Helpers ──────────────────────────────────────────────────────────────────────────

    private fun cut(): File = write("cut.mp4", withMdatSize(whole.copyOf(moovOffset.toInt()), 0L))

    private fun donor(): File = write("donor.mp4", whole)

    private fun salvage(
        source: File,
        target: File = File(folder.root, "out/rebuilt.mp4"),
        spec: Mp4Salvage.Spec = this.spec,
        donors: List<File> = listOf(donor()),
        freeBytes: (File) -> Long = { Long.MAX_VALUE / 2 },
        validate: (File) -> Mp4Verdict = ::readBack,
        decodesFrame: (File) -> Boolean = { true },
    ): Mp4Salvage.Outcome {
        target.parentFile!!.mkdirs()
        return Mp4Salvage.salvage(source, target, spec, donors, freeBytes, validate, decodesFrame)
    }

    private fun assertRefused(
        source: File,
        spec: Mp4Salvage.Spec,
        reason: String,
        donors: List<File> = listOf(donor()),
        target: File = File(folder.root, "out/rebuilt.mp4"),
    ) {
        val before = source.readBytes()
        val existed = target.exists()
        val outcome = salvage(source, target = target, spec = spec, donors = donors)
        assertWithMessage(outcome.toString()).that(outcome).isInstanceOf(Mp4Salvage.Outcome.Refused::class.java)
        assertThat((outcome as Mp4Salvage.Outcome.Refused).reason).contains(reason)
        assertThat(source.readBytes()).isEqualTo(before)
        if (!existed) assertThat(target.exists()).isFalse()
        assertThat(Mp4Salvage.workFileFor(target).exists()).isFalse()
    }

    /** Stands in for the platform's reader: describes the file from the index that was written. */
    private fun readBack(file: File): Mp4Verdict {
        val tables = Tables.of(file.readBytes())
        return Mp4Verdict.Playable(
            Mp4Metadata.unknown().copy(durationMs = tables.sizes.size * 1_000L / 15, width = tables.width, height = tables.height),
        )
    }

    private fun assertMatchesOriginal(file: File, frames: Int) {
        val bytes = file.readBytes()
        val tables = Tables.of(bytes)
        assertThat(tables.sizes).isEqualTo(wholeTables.sizes.take(frames))
        assertThat(tables.offsets).isEqualTo(wholeTables.offsets.take(frames))
        assertThat(tables.sync).isEqualTo(wholeTables.sync.filter { it <= frames })
        assertThat(tables.width).isEqualTo(160)
        assertThat(tables.height).isEqualTo(120)
        // The media bytes are the original's, byte for byte.
        val end = (tables.offsets.last() + tables.sizes.last()).toInt()
        assertThat(bytes.copyOfRange((mdatOffset + 8).toInt(), end)).isEqualTo(whole.copyOfRange((mdatOffset + 8).toInt(), end))
        // The media box now states its true size, and the index follows it.
        val boxes = topLevel(bytes)
        val mdat = boxes.first { it.first == "mdat" }
        assertThat(mdat.second + mdat.third).isEqualTo(end.toLong())
        assertThat(boxes.last().first).isEqualTo("moov")
        assertThat(boxes.last().second + boxes.last().third).isEqualTo(bytes.size.toLong())
    }

    private fun write(name: String, bytes: ByteArray): File = File(folder.root, name).apply { writeBytes(bytes) }

    private fun withMdatSize(file: File, size: Long): File = file.apply { writeBytes(withMdatSize(readBytes(), size)) }

    /** Sets the 32-bit size field of the media box (at its fixture offset). */
    private fun withMdatSize(bytes: ByteArray, size: Long): ByteArray =
        bytes.copyOf().also { u32(size).copyInto(it, destinationOffset = mdatOffset.toInt()) }

    private fun nal(payload: ByteArray): ByteArray = u32(payload.size.toLong()) + payload

    private fun u32(v: Long) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int =
        (0..haystack.size - needle.size).firstOrNull { i -> needle.indices.all { haystack[i + it] == needle[it] } } ?: -1

    /** The SPS and PPS out of the fixture's `avcC`. */
    private fun avcParameterSets(bytes: ByteArray): Pair<ByteArray, ByteArray> {
        val entry = Tables.of(bytes).sampleEntry
        val avcC = indexOf(entry, "avcC".toByteArray(Charsets.US_ASCII)) + 4
        var p = avcC + 5
        p += 1 // number of SPS (one)
        val spsLength = be(entry, p, 2).toInt()
        val sps = entry.copyOfRange(p + 2, p + 2 + spsLength)
        p += 2 + spsLength + 1 // and the number of PPS (one)
        val ppsLength = be(entry, p, 2).toInt()
        return sps to entry.copyOfRange(p + 2, p + 2 + ppsLength)
    }

    /** The top-level boxes of [bytes] as (type, offset, size). */
    private fun topLevel(bytes: ByteArray): List<Triple<String, Long, Long>> {
        val out = mutableListOf<Triple<String, Long, Long>>()
        var o = 0L
        while (o + 8 <= bytes.size) {
            val size32 = be(bytes, o.toInt(), 4)
            val type = String(bytes, o.toInt() + 4, 4, Charsets.US_ASCII)
            val size = when (size32) {
                1L -> be(bytes, o.toInt() + 8, 8).takeIf { it != 0L } ?: (bytes.size - o)
                0L -> bytes.size - o
                else -> size32
            }
            out += Triple(type, o, size)
            if (o + size > bytes.size) break
            o += size
        }
        return out
    }

    private class Tables(
        val offsets: List<Long>,
        val sizes: List<Int>,
        /** 1-based, as `stss` states them. */
        val sync: List<Int>,
        val sampleEntry: ByteArray,
        val width: Int,
        val height: Int,
    ) {
        companion object {
            /** Reads the first track's sample tables; enough for a single-track file. */
            fun of(bytes: ByteArray): Tables {
                val stbl = find(bytes, 0, bytes.size, listOf("moov", "trak", "mdia", "minf", "stbl"))!!
                fun table(type: String) = find(bytes, stbl.first, stbl.second, listOf(type))
                val stsz = table("stsz")!!
                val count = be(bytes, stsz.first + 8, 4).toInt()
                val sizes = (0 until count).map { be(bytes, stsz.first + 12 + 4 * it, 4).toInt() }
                val chunkOffsets = table("stco")?.let { stco -> (0 until be(bytes, stco.first + 4, 4).toInt()).map { be(bytes, stco.first + 8 + 4 * it, 4) } }
                    ?: table("co64")!!.let { co64 -> (0 until be(bytes, co64.first + 4, 4).toInt()).map { be(bytes, co64.first + 8 + 8 * it, 8) } }
                // Expand sample-to-chunk: a muxer may put several samples in one chunk.
                val stsc = table("stsc")!!
                val runs = (0 until be(bytes, stsc.first + 4, 4).toInt()).map {
                    be(bytes, stsc.first + 8 + 12 * it, 4).toInt() to be(bytes, stsc.first + 12 + 12 * it, 4).toInt()
                }
                val offsets = mutableListOf<Long>()
                for ((chunk, chunkOffset) in chunkOffsets.withIndex()) {
                    val perChunk = runs.last { it.first <= chunk + 1 }.second
                    var at = chunkOffset
                    repeat(perChunk) {
                        if (offsets.size < count) {
                            offsets += at
                            at += sizes[offsets.size - 1]
                        }
                    }
                }
                val stss = table("stss")!!
                val sync = (0 until be(bytes, stss.first + 4, 4).toInt()).map { be(bytes, stss.first + 8 + 4 * it, 4).toInt() }
                val stsd = table("stsd")!!
                val entrySize = be(bytes, stsd.first + 8, 4).toInt()
                val entry = bytes.copyOfRange(stsd.first + 8, stsd.first + 8 + entrySize)
                return Tables(offsets, sizes, sync, entry, be(entry, 32, 2).toInt(), be(entry, 34, 2).toInt())
            }

            /** Payload (start, end) of the box at [path] inside `bytes[from, to)`. */
            private fun find(bytes: ByteArray, from: Int, to: Int, path: List<String>): Pair<Int, Int>? {
                var o = from
                while (o + 8 <= to) {
                    val size = be(bytes, o, 4).let { if (it == 1L) be(bytes, o + 8, 8) else it }.toInt()
                    if (size < 8) return null
                    val type = String(bytes, o + 4, 4, Charsets.US_ASCII)
                    if (type == path.first()) {
                        return if (path.size == 1) (o + 8) to (o + size) else find(bytes, o + 8, o + size, path.drop(1))
                    }
                    o += size
                }
                return null
            }
        }
    }

    private companion object {
        fun be(bytes: ByteArray, at: Int, n: Int): Long {
            var v = 0L
            for (i in 0 until n) v = (v shl 8) or (bytes[at + i].toLong() and 0xFF)
            return v
        }
    }
}
