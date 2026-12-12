package io.github.tunlezah.roadguard.map

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Resumable HTTP download for offline map data.
 *
 * The requirements come straight from the product brief: automatic installation, progress, retry,
 * pause and resume, verification and corruption recovery. The implementation is deliberately
 * small and dependency-light:
 *
 *  * **Resume** uses a byte-`Range` request against the partial file's length. A server that
 *    answers 200 instead of 206 is handled by restarting from zero rather than silently
 *    concatenating a second copy of the file onto the first, which is the classic bug here. The
 *    response that began the part leaves its strong validator ([strongValidatorOf]) in a small
 *    file beside it, sent back as `If-Range`, so a file republished in between arrives whole
 *    rather than spliced onto the old one's start. A 416 means there is nothing past the part.
 *    The part is then the finished download (the app stopped before installing it) only if it is
 *    exactly as long as the server's file, which the 416's `Content-Range` header states
 *    ([totalLengthOf416]): with no validator saved, a part can be the head of an earlier, larger version of
 *    the archive, and the installer's checks read the front of the file, where a missing tail
 *    does not show. A 416 that states no length is believed only when the part is not short of
 *    a published size. Any other part is discarded and fetched again once.
 *  * **Progress** is reported by callback, throttled to whole percent, so a 700 MB download does
 *    not push thousands of state updates through Compose.
 *  * **Integrity** is a published SHA-256 when the source publishes one. Most OpenStreetMap
 *    extract mirrors do not, so the caller also verifies structurally -- a download that is far
 *    too short or that the map renderer cannot open is rejected either way.
 *  * **Size** is bounded by a generous ceiling derived from the catalogue's published figure
 *    ([ceilingFor]), not held to that figure exactly. The archive can be republished by its own
 *    workflow (see the comment in `assets/map_packages.json`), so the bytes may legitimately
 *    differ in size from what an installed build's catalogue says; an exact match would make every
 *    installed build fail every map install after the first republish. The ceiling exists only to
 *    stop a runaway or hostile server filling the phone's storage. At the other end, a stream that
 *    ends cleanly well short of the published size ([MapInstaller.isShortOfPublished]) has not
 *    finished, so it fails but keeps its `.part` file and the next attempt resumes it.
 *  * **Atomicity** is the caller's job via [MapInstaller]: this class only ever writes to a
 *    `.part` file.
 */
class MapDownloader(
    private val client: OkHttpClient = defaultClient(),
) {

    /**
     * Downloads [url] into `[target].part`, resuming if a partial file exists.
     *
     * @param expectedSize the catalogue's published size, or null when it states none, in which
     *   case the length is not checked here (the caller's structural verification still runs).
     * @param onProgress called with (bytesDownloaded, totalBytes or null, bytesPerSecond or null).
     * @return the completed `.part` file, or a failure. Cancellation of the calling coroutine, a
     *   network error, or a stream that ends cleanly too short all leave the partial file in place
     *   so the next attempt resumes with a Range request. Only a download that passes the size
     *   ceiling, or fails a pinned checksum, is deleted, because resuming into it would only repeat
     *   the fault. The part's validator file ([validatorFor]) is deleted whenever the part is, and
     *   when the finished part is returned.
     */
    suspend fun download(
        url: String,
        target: File,
        expectedSha256: String? = null,
        expectedSize: Long? = null,
        onProgress: (Long, Long?, Long?) -> Unit = { _, _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val partial = partialFor(target)
            val validator = validatorFor(target)
            partial.parentFile?.mkdirs()
            var existing = if (partial.exists()) partial.length() else 0L
            if (exceedsCeiling(existing, expectedSize)) {
                // Left over from a runaway server or a very different archive. Resuming would only
                // add to bytes that can never be accepted, so start again.
                Log.i(TAG, "partial download is $existing bytes, above the ceiling for the published $expectedSize; restarting")
                deletePart(partial, validator)
                existing = 0L
            }
            // A validator with no bytes beside it describes nothing.
            if (existing == 0L) validator.delete()

            val finished = transfer(url, partial, validator, existing, expectedSize, onProgress)
                ?: run {
                    // The server refused the Range outright (416) and the part is not the whole
                    // archive, or nothing shows that it is: it was begun against a different file,
                    // or is damaged. No Range request can fix that, so start again from zero --
                    // once. A second refusal, or any other failure, is reported like any other.
                    Log.i(TAG, "server refused to resume a partial download that is not the finished file; restarting once")
                    deletePart(partial, validator)
                    transfer(url, partial, validator, 0L, expectedSize, onProgress)
                        ?: throw MapHttpException(HTTP_RANGE_NOT_SATISFIABLE, url)
                }

            if (expectedSha256 != null) {
                val actual = sha256(finished)
                if (!actual.equals(expectedSha256, ignoreCase = true)) {
                    deletePart(partial, validator)
                    throw IOException("checksum mismatch: expected $expectedSha256, got $actual")
                }
            }
            // Handed on whole: there is nothing left to resume, so nothing left to validate.
            validator.delete()
            finished
        }
    }

    /**
     * One request: resumes [partial] from [existing] bytes (or fetches the whole file from zero)
     * and returns it once the stream has ended with an archive that is not short.
     *
     * @return null only when a Range request was refused with 416 and the part cannot be shown to
     *   be the whole file, which the caller answers by starting again once. A 416 normally states
     *   the file's length ([totalLengthOf416]); the part is then returned as it is -- typically the
     *   app was stopped between the download finishing and the install -- only if it is exactly
     *   that long. Longer or shorter, it is the start of some other version. A 416 that states no
     *   length is believed only when the part is not short of the published size; with no
     *   published size either, nothing says the part is whole, and losing a finished download
     *   costs one download where installing a truncated one costs a map with holes.
     */
    private suspend fun transfer(
        url: String,
        partial: File,
        validator: File,
        startAt: Long,
        expectedSize: Long?,
        onProgress: (Long, Long?, Long?) -> Unit,
    ): File? {
        var existing = startAt
        val savedValidator = if (existing > 0) readValidator(validator) else null
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .apply {
                if (existing > 0) {
                    header("Range", "bytes=$existing-")
                    // With If-Range a server whose file has changed since the part was begun sends
                    // the whole new file (200) instead of the rest of the new one spliced onto the
                    // start of the old. Without a saved validator -- a part from an older build, or
                    // a server that sent none -- resume as before.
                    savedValidator?.let { header("If-Range", it) }
                }
            }
            .build()

        client.newCall(request).execute().use { response ->
            if (existing > 0 && response.code == HTTP_RANGE_NOT_SATISFIABLE) {
                val serverLength = totalLengthOf416(response.header("Content-Range"))
                val whole = when {
                    serverLength != null -> existing == serverLength
                    expectedSize != null -> !MapInstaller.isShortOfPublished(existing, expectedSize)
                    else -> false
                }
                if (!whole) return null
                Log.i(TAG, "server has nothing past byte $existing; treating the partial download as finished")
                return partial
            }
            if (!response.isSuccessful) {
                throw MapHttpException(response.code, url)
            }
            // A 200 in reply to a Range request means the server ignored it, or (with If-Range)
            // that the file has changed, so anything we already have must be discarded rather
            // than appended to.
            if (existing > 0 && response.code != 206) {
                Log.i(TAG, "server sent the whole file (HTTP ${response.code}) instead of the rest; restarting download")
                deletePart(partial, validator)
                existing = 0L
            }
            // A download from zero remembers which version of the file it is collecting, so a
            // later resume can ask for the rest of that version only. A 206 keeps the saved one.
            if (existing == 0L) saveValidator(validator, strongValidatorOf(response.header("ETag"), response.header("Last-Modified")))

            val body = response.body ?: throw IOException("empty response body")
            val remaining = body.contentLength().takeIf { it >= 0 }
            val total = remaining?.let { existing + it }
            if (total != null && exceedsCeiling(total, expectedSize)) {
                // The server has said up front that it will send far more than any republish
                // of the catalogued archive could be, so there is no reason to read a byte.
                deletePart(partial, validator)
                throw IOException("server announced $total bytes, above the ceiling for the published $expectedSize")
            }

            var overran = false
            RandomAccessFile(partial, "rw").use { output ->
                output.seek(existing)
                body.source().use { source ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    var downloaded = existing
                    var lastReportedPercent = -1
                    var lastReportAtMs = System.currentTimeMillis()
                    var bytesSinceReport = 0L

                    while (currentCoroutineContext().isActive) {
                        val read = source.read(buffer, 0, buffer.size)
                        if (read == -1) break
                        // Checked before the write, so not one byte past the ceiling reaches
                        // storage. A server that sends no Content-Length, or lies in it, is
                        // caught here.
                        if (exceedsCeiling(downloaded + read, expectedSize)) {
                            overran = true
                            break
                        }
                        output.write(buffer, 0, read)
                        downloaded += read
                        bytesSinceReport += read

                        val percent = total?.takeIf { it > 0 }
                            ?.let { ((downloaded * 100) / it).toInt() }
                            ?: -1
                        val nowMs = System.currentTimeMillis()
                        val elapsed = nowMs - lastReportAtMs
                        if (percent != lastReportedPercent || elapsed >= PROGRESS_INTERVAL_MS) {
                            val rate = if (elapsed > 0) bytesSinceReport * 1000 / elapsed else null
                            onProgress(downloaded, total, rate)
                            lastReportedPercent = percent
                            lastReportAtMs = nowMs
                            bytesSinceReport = 0
                        }
                    }
                    // The write is flushed to storage before the file is considered complete:
                    // an unflushed tail would fail verification on the next start for no
                    // reason the user could act on.
                    output.fd.sync()
                }
            }

            if (overran) {
                deletePart(partial, validator)
                throw IOException("server sent more than the ceiling for the published $expectedSize bytes")
            }
            if (!currentCoroutineContext().isActive) throw IOException("download cancelled")

            val length = partial.length()
            if (MapInstaller.isShortOfPublished(length, expectedSize)) {
                // The stream ended cleanly but well before the archive could be complete: a
                // dropped connection that looked like an orderly close. The bytes so far are
                // good, so they are kept -- with their validator -- for a Range request next time.
                throw IOException("download stopped short: $length of the published $expectedSize bytes; will resume")
            }
            return partial
        }
    }

    fun partialFor(target: File): File = File(target.parentFile, target.name + PART_SUFFIX)

    /**
     * Where the validator of [target]'s partial download is kept: beside the part, never inside a
     * package directory, and with an extension no map lookup accepts.
     */
    fun validatorFor(target: File): File = File(target.parentFile, target.name + PART_SUFFIX + VALIDATOR_SUFFIX)

    fun discardPartial(target: File) {
        runCatching { deletePart(partialFor(target), validatorFor(target)) }
    }

    /** The part and its validator always go together. */
    private fun deletePart(partial: File, validator: File) {
        partial.delete()
        validator.delete()
    }

    /**
     * The saved validator, if it is one the client can send. A file written by a damaged or a
     * future build could hold anything, and one that cannot be sent would fail every resume.
     */
    private fun readValidator(file: File): String? =
        runCatching { file.takeIf { it.isFile }?.readText()?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() && isSendableValidator(it) }

    private fun saveValidator(file: File, value: String?) {
        if (value == null) {
            file.delete()
        } else {
            runCatching { file.writeText(value) }.onFailure { file.delete() }
        }
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { stream ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val read = stream.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** A non-2xx response, carrying the status so the caller can distinguish 404 from 5xx. */
    class MapHttpException(val statusCode: Int, url: String) :
        IOException("HTTP $statusCode for $url")

    companion object {
        private const val TAG = "RoadguardMapDownload"
        const val PART_SUFFIX = ".part"

        /** Appended to the part's name for the file holding its validator. */
        const val VALIDATOR_SUFFIX = ".validator"

        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_INTERVAL_MS = 500L

        /**
         * Identifies Roadguard to the tile/extract host.
         *
         * OpenStreetMap-derived data sources ask automated clients to identify themselves; a
         * generic or absent User-Agent is grounds for being blocked, and being blocked would break
         * first-run map installation for every user.
         */
        const val USER_AGENT = "Roadguard/1.0 (offline dashcam; +https://github.com/tunlezah/Roadguard)"

        /**
         * The validator to resume against: a strong `ETag`, else `Last-Modified`, else null.
         *
         * A weak ETag (`W/"..."`) promises only that two versions mean the same, not that their
         * bytes match, and If-Range must not be used with one, so it is skipped for the date. So
         * is a value the HTTP client cannot send back ([isSendableValidator]).
         */
        fun strongValidatorOf(etag: String?, lastModified: String?): String? {
            val strongEtag = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") && isSendableValidator(it) }
            return strongEtag ?: lastModified?.trim()?.takeIf { it.isNotEmpty() && isSendableValidator(it) }
        }

        /** The longest validator kept. Real ETags and dates are a few dozen characters. */
        const val MAX_VALIDATOR_CHARS = 512

        /**
         * True when [value] can go out as an `If-Range` header: printable ASCII only, and not
         * absurdly long. The HTTP client refuses to build a request with any other character in a
         * header, so a server that sent one would otherwise make every later resume fail before
         * a request was made, until the map was removed. Such a validator is treated as absent.
         */
        fun isSendableValidator(value: String): Boolean =
            value.length <= MAX_VALIDATOR_CHARS && value.all { it.code in 0x20..0x7E }

        private val UNSATISFIED_RANGE = Regex("bytes \\*/([0-9]+)", RegexOption.IGNORE_CASE)

        /**
         * The length of the server's file as a 416 states it in `Content-Range`: the word `bytes`
         * (any case), a space, an asterisk, a slash and the length in digits, with nothing else
         * but surrounding whitespace. Null for an absent header, any other form, or a length too
         * large for a [Long].
         */
        fun totalLengthOf416(contentRange: String?): Long? {
            val match = contentRange?.trim()?.let { UNSATISFIED_RANGE.matchEntire(it) } ?: return null
            return match.groupValues[1].toLongOrNull()
        }

        /** The smallest margin the ceiling allows above a published size: 64 MiB. */
        const val CEILING_MIN_MARGIN_BYTES = 64L * 1024 * 1024

        /**
         * The most bytes accepted for an archive whose catalogue entry says [published]: the
         * published size plus half of it again, or plus 64 MiB if that is more.
         *
         * Generous on purpose. Its only job is to stop a runaway or hostile server filling the
         * phone's storage; a republished archive that grew is legitimate and must pass. Half again
         * is far more growth than a rebuild of the same region from newer OpenStreetMap data
         * should produce (reasoned, not measured), and the 64 MiB floor keeps small packages from
         * having a ceiling so tight that an ordinary rebuild would trip it. Saturates rather than
         * overflowing.
         */
        fun ceilingFor(published: Long): Long {
            val margin = maxOf(published / 2, CEILING_MIN_MARGIN_BYTES)
            return if (published > Long.MAX_VALUE - margin) Long.MAX_VALUE else published + margin
        }

        /** True when [bytes] is past the ceiling for the catalogue's [published] size; never when it states none. */
        fun exceedsCeiling(bytes: Long, published: Long?): Boolean =
            published != null && bytes > ceilingFor(published)

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
