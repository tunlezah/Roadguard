package io.github.tunlezah.roadguard.location

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Writes a GPX 1.1 track incrementally and crash-safely.
 *
 * A dashcam cannot buffer a whole drive and write the file at the end: the process may be
 * killed at any moment, and the drive that gets killed is exactly the one worth keeping. So
 * every point is appended in place and the closing tags are rewritten each time.
 *
 * The trick that makes that cheap: the file always ends with the closing
 * `</trkseg></trk></gpx>` tags, and the next append seeks back over them, writes the new
 * point, and writes the tags again. The file on disk is therefore *always* a valid,
 * openable GPX document -- even if the phone loses power mid-drive -- and no rewrite of
 * earlier content is ever needed.
 *
 * ### How often it reaches the disk
 *
 * Every append is a write into the page cache; `fsync` runs at most once per [syncIntervalMs].
 * One fix a second with an fsync each would be 3,600 flushes an hour on the same eMMC the video
 * encoder is writing to, for the sake of at most one second of track. A few seconds of
 * exposure is the right trade, and [flush] and [close] force the last points out.
 *
 * GPS never leaves the device: this file is written to Roadguard's own storage and is only
 * shared if the user explicitly shares it.
 */
class GpxWriter(
    private val file: File,
    private val creator: String = "Roadguard",
    private val syncIntervalMs: Long = 0L,
    private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {

    private val timestampFormat = SimpleDateFormat(TIMESTAMP_PATTERN, Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private var handle: RandomAccessFile? = null
    private var pointCount = 0
    private var lastSyncAt = 0L
    private var dirty = false

    /** Points appended through this writer; a reopened file's earlier points are not counted. */
    val points: Int get() = pointCount

    /**
     * True when [open] found an existing file without its closing tags and cut it back to the last
     * whole track point. For the caller's log; the file is valid again either way.
     */
    var repairedOnOpen: Boolean = false
        private set

    /** Creates the file with an empty track, or reopens an existing one for appending. */
    @Throws(IOException::class)
    fun open(trackName: String) {
        file.parentFile?.mkdirs()
        val existing = file.exists() && file.length() > 0
        val raf = RandomAccessFile(file, "rw")
        handle = raf
        if (!existing) {
            raf.setLength(0)
            raf.write(header(trackName).toByteArray())
            raf.write(FOOTER.toByteArray())
            raf.fd.sync()
        } else if (endsWithFooter(raf)) {
            // Reopening an intact track: position just before the closing tags.
            val trailer = FOOTER.toByteArray()
            raf.seek(raf.length() - trailer.size)
        } else {
            repairedOnOpen = true
            repair(raf, trackName)
        }
        lastSyncAt = clock()
    }

    /**
     * Makes a track that lost its ending valid again, keeping every whole point.
     *
     * The file ends with the closing tags at every moment the writer leaves it, so a file that
     * does not was cut off in the middle of an append: by a power loss, or by a kill between the
     * page cache and the disk. What follows the last whole point can be half a point, half the
     * closing tags, or the zero bytes a filesystem leaves when it extended the file and never
     * wrote the data. Appending after any of that would bury the garbage in the middle of the
     * document and leave a file no GPX reader opens. So the file is cut back to the end of the
     * last complete `</trkpt>` -- or, with no point at all, to the opening of the track segment --
     * and the closing tags are written again. A file without even that is not a track this
     * writer can continue, and starts again empty.
     */
    private fun repair(raf: RandomAccessFile, trackName: String) {
        val lastPoint = lastIndexOf(raf, POINT_END)
        val cut = if (lastPoint >= 0) {
            lastPoint + POINT_END.size
        } else {
            val segment = lastIndexOf(raf, SEGMENT_START)
            if (segment >= 0) segment + SEGMENT_START.size else -1L
        }
        if (cut < 0) {
            raf.setLength(0)
            raf.seek(0)
            raf.write(header(trackName).toByteArray())
        } else {
            raf.setLength(cut)
            raf.seek(cut)
        }
        raf.write(FOOTER.toByteArray())
        raf.fd.sync()
    }

    /**
     * Appends one track point.
     *
     * @param speedMps optional; written as a `gpxtpx`-style extension, which is what Garmin,
     *   Strava and most desktop tools read. Consumers that do not understand the extension
     *   simply ignore it, so the file stays maximally portable.
     */
    @Throws(IOException::class)
    fun append(
        latitude: Double,
        longitude: Double,
        altitudeMetres: Double?,
        epochMs: Long,
        speedMps: Float?,
        accuracyMetres: Float?,
        satellites: Int?,
    ) {
        val raf = handle ?: throw IOException("GpxWriter.open must be called first")
        val trailer = FOOTER.toByteArray()
        val insertAt = (raf.length() - trailer.size).coerceAtLeast(0L)
        raf.seek(insertAt)
        raf.write(point(latitude, longitude, altitudeMetres, epochMs, speedMps, accuracyMetres, satellites).toByteArray())
        raf.write(trailer)
        pointCount++
        dirty = true
        val now = clock()
        if (syncIntervalMs <= 0L || now - lastSyncAt >= syncIntervalMs) flush(now)
    }

    /** Forces everything written so far onto storage. */
    fun flush(now: Long = clock()) {
        val raf = handle ?: return
        if (!dirty) return
        runCatching { raf.fd.sync() }
        dirty = false
        lastSyncAt = now
    }

    override fun close() {
        flush()
        runCatching { handle?.close() }
        handle = null
    }

    private fun header(trackName: String): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine(
            """<gpx version="1.1" creator="$creator" """ +
                """xmlns="http://www.topografix.com/GPX/1/1" """ +
                """xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1">""",
        )
        appendLine("  <metadata>")
        appendLine("    <name>${escape(trackName)}</name>")
        appendLine("    <time>${timestampFormat.format(Date(clock()))}</time>")
        appendLine("  </metadata>")
        appendLine("  <trk>")
        appendLine("    <name>${escape(trackName)}</name>")
        appendLine("    <trkseg>")
    }

    private fun point(
        latitude: Double,
        longitude: Double,
        altitudeMetres: Double?,
        epochMs: Long,
        speedMps: Float?,
        accuracyMetres: Float?,
        satellites: Int?,
    ): String = buildString {
        append("""      <trkpt lat="${"%.6f".format(Locale.US, latitude)}" """)
        appendLine("""lon="${"%.6f".format(Locale.US, longitude)}">""")
        altitudeMetres?.let { appendLine("        <ele>${"%.1f".format(Locale.US, it)}</ele>") }
        appendLine("        <time>${timestampFormat.format(Date(epochMs))}</time>")
        satellites?.takeIf { it > 0 }?.let { appendLine("        <sat>$it</sat>") }
        accuracyMetres?.let { appendLine("        <hdop>${"%.1f".format(Locale.US, it)}</hdop>") }
        if (speedMps != null) {
            appendLine("        <extensions>")
            appendLine("          <gpxtpx:TrackPointExtension>")
            appendLine("            <gpxtpx:speed>${"%.2f".format(Locale.US, speedMps)}</gpxtpx:speed>")
            appendLine("          </gpxtpx:TrackPointExtension>")
            appendLine("        </extensions>")
        }
        appendLine("      </trkpt>")
    }

    companion object {
        private const val TIMESTAMP_PATTERN = "yyyy-MM-dd'T'HH:mm:ss'Z'"

        /** Kept as a constant because [append] seeks back over exactly this many bytes. */
        const val FOOTER = "    </trkseg>\n  </trk>\n</gpx>\n"

        /** The end of a whole track point as [point] writes it; a repair cuts back to here. */
        private val POINT_END = "</trkpt>\n".toByteArray()

        /** The end of the segment's opening tag; a repair of a track with no points cuts to here. */
        private val SEGMENT_START = "<trkseg>\n".toByteArray()

        private const val SEARCH_CHUNK = 64 * 1024

        private fun endsWithFooter(raf: RandomAccessFile): Boolean {
            val trailer = FOOTER.toByteArray()
            if (raf.length() < trailer.size) return false
            val tail = ByteArray(trailer.size)
            raf.seek(raf.length() - trailer.size)
            raf.readFully(tail)
            return tail.contentEquals(trailer)
        }

        /**
         * Offset of the last occurrence of [pattern] in the file, or -1.
         *
         * Reads backwards a chunk at a time, overlapping by the pattern's length so a match across
         * a chunk boundary is still found: the last point is near the end, so this normally reads
         * one chunk, and a long track is never loaded whole.
         */
        private fun lastIndexOf(raf: RandomAccessFile, pattern: ByteArray): Long {
            val length = raf.length()
            if (length < pattern.size) return -1L
            val buffer = ByteArray(SEARCH_CHUNK + pattern.size - 1)
            var end = length
            while (end >= pattern.size) {
                val start = (end - buffer.size).coerceAtLeast(0L)
                val count = (end - start).toInt()
                raf.seek(start)
                raf.readFully(buffer, 0, count)
                var i = count - pattern.size
                while (i >= 0) {
                    var matches = true
                    for (j in pattern.indices) {
                        if (buffer[i + j] != pattern[j]) {
                            matches = false
                            break
                        }
                    }
                    if (matches) return start + i
                    i--
                }
                if (start == 0L) break
                end = start + pattern.size - 1
            }
            return -1L
        }

        private val NAME_LINE = Regex("""(?m)^([ \t]*)<name>.*?</name>$""")

        /**
         * Renames a finished track in place.
         *
         * The name is written into the header when the file is opened, which is before the trip
         * has been named. Once the ends are known ("Harrison → Braddon") the two `<name>` elements
         * are rewritten through a temporary file and an atomic rename, so a crash mid-rewrite
         * leaves the old file rather than half of the new one. Track points carry no `<name>`, so
         * the pattern cannot touch them.
         *
         * The rename is only atomic for what has reached the disk. The temporary file is synced
         * before the rename, or a power loss soon after could leave the track's name pointing at
         * a file whose data never left the page cache -- an empty track in place of a whole
         * drive. The directory is synced after it, so the rename itself survives too.
         */
        fun rename(file: File, trackName: String): Boolean = runCatching {
            if (!file.isFile) return false
            val text = file.readText()
            val replaced = NAME_LINE.replace(text) { match -> "${match.groupValues[1]}<name>${escape(trackName)}</name>" }
            if (replaced == text) return true
            val temp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(temp).use { out ->
                out.write(replaced.toByteArray())
                out.fd.sync()
            }
            if (temp.renameTo(file)) {
                file.parentFile?.let(::syncDirectory)
                return true
            }
            file.writeText(replaced)
            temp.delete()
            true
        }.getOrDefault(false)

        /**
         * Reads the track points back, thinned to at most [maxPoints], for drawing a route sketch.
         *
         * A regular expression over Roadguard's own output rather than an XML parser: the file was
         * written by [point] above, one `trkpt` open tag per line, and this is a picture, not a
         * measurement.
         *
         * ### Why it streams
         *
         * A long drive's track is a file of thousands of points and several megabytes. Reading the
         * whole thing into a string and matching every point across it -- as this once did -- costs
         * that much memory and time per track, and the gallery reads one per trip, so on a modest
         * phone it was the reason a list of routes was slow to appear. It now reads a line at a time,
         * skips the ~85% of lines that are not a track point with a cheap substring test before the
         * regex runs at all, and keeps only the coordinates, never the file. Memory is a few hundred
         * kilobytes of doubles at most, whatever the drive's length.
         */
        fun readPoints(file: File, maxPoints: Int = 64): List<Pair<Double, Double>> = runCatching {
            if (!file.isFile) return emptyList()
            val all = ArrayList<Pair<Double, Double>>()
            file.bufferedReader().useLines { lines ->
                for (line in lines) {
                    // The point tag is one line; most lines (ele, time, sat, hdop, extensions) are
                    // not, so a substring test keeps the regex off all but the lines that can match.
                    if (!line.contains("<trkpt ")) continue
                    val match = TRACK_POINT.find(line) ?: continue
                    all.add(match.groupValues[1].toDouble() to match.groupValues[2].toDouble())
                }
            }
            if (all.size <= maxPoints) return all
            val step = all.size.toDouble() / maxPoints
            List(maxPoints) { i -> all[(i * step).toInt().coerceAtMost(all.size - 1)] }
        }.getOrDefault(emptyList())

        /**
         * Flushes a directory's entries, so a rename inside it is on the disk. Best effort: not
         * every filesystem lets a directory be opened for this, and the rename has happened anyway.
         */
        private fun syncDirectory(dir: File) {
            runCatching { FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) } }
        }

        private val TRACK_POINT = Regex("""<trkpt lat="(-?[0-9.]+)" lon="(-?[0-9.]+)">""")

        private fun escape(value: String): String = value
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
