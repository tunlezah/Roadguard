package io.github.tunlezah.roadguard.map

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * The downloader against a fake server.
 *
 * The "server" is an OkHttp interceptor that answers every request itself, so nothing touches the
 * network and the test controls exactly what is sent: how many bytes, whether a Content-Length
 * announces them, and whether a Range request is honoured. The body counts how many bytes the
 * downloader actually pulled, which is how "cut off as soon as it passes the ceiling" is checked
 * rather than assumed.
 *
 * The published size is a ceiling with a generous margin, not an exact figure: the archive can be
 * republished larger or slightly smaller (see `assets/map_packages.json`). The ceiling tests send
 * a little over 64 MiB each, because that is the smallest margin the ceiling allows.
 *
 * Pure JVM: `android.util.Log` returns defaults in unit tests.
 */
class MapDownloaderTest {

    @get:Rule val folder = TemporaryFolder()

    private val url = "https://example.invalid/au-all.pmtiles"
    private val published = 300_000L
    private val ceiling = MapDownloader.ceilingFor(published)

    @Test
    fun `a download of exactly the published size succeeds`() = runBlocking {
        val server = FakeServer(fileBytes = published, announceLength = true)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published)
    }

    @Test
    fun `a republished archive one byte larger is accepted`() = runBlocking {
        val server = FakeServer(fileBytes = published + 1, announceLength = true)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published + 1)
    }

    @Test
    fun `a republished archive ten percent larger is accepted`() = runBlocking {
        val larger = published + published / 10
        val server = FakeServer(fileBytes = larger, announceLength = true)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(larger)
    }

    @Test(timeout = 60_000)
    fun `a download that reaches exactly the ceiling is accepted`() = runBlocking {
        val server = FakeServer(fileBytes = ceiling, announceLength = false)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(ceiling)
    }

    @Test(timeout = 60_000)
    fun `a download one byte over the ceiling is cut off and its partial deleted`() = runBlocking {
        // No Content-Length: only the running count can stop this.
        val server = FakeServer(fileBytes = ceiling + 1, announceLength = false, etag = "\"v1\"")
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).contains("ceiling")
        assertThat(server.bytesPulled).isAtMost(ceiling + READ_CHUNK)
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test(timeout = 60_000)
    fun `a server that lies in its Content-Length is still cut off at the ceiling`() = runBlocking {
        // Announces the published size, then never stops. OkHttp itself would normally refuse the
        // extra bytes on a real connection; the ceiling does not rely on that.
        val server = FakeServer(fileBytes = Long.MAX_VALUE, announceLength = true, announcedLength = published)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        // At most one read past the ceiling is pulled off the wire, and none of it is kept.
        assertThat(server.bytesPulled).isAtMost(ceiling + READ_CHUNK)
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `a server that announces more than the ceiling is not read at all`() = runBlocking {
        val server = FakeServer(fileBytes = ceiling + 1, announceLength = true)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).contains("ceiling")
        assertThat(server.bytesPulled).isEqualTo(0L)
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `a download slightly short of the published size is handed on for the installer to judge`() = runBlocking {
        // Within the installer's tolerance, so not "short": a republish may shrink a little.
        val server = FakeServer(fileBytes = published - 1, announceLength = false)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published - 1)
    }

    @Test
    fun `a stream that ends cleanly well short fails, keeps its partial, and the next attempt resumes`() = runBlocking {
        val cutAt = 200_000L
        assertThat(MapInstaller.isShortOfPublished(cutAt, published)).isTrue()
        val server = FakeServer(fileBytes = published, announceLength = false, honourRange = true, endAt = cutAt)
        val target = target()

        val first = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(first.isFailure).isTrue()
        assertThat(first.exceptionOrNull()!!.message).contains("stopped short")
        assertThat(partialOf(target).length()).isEqualTo(cutAt)

        server.endAt = null
        val second = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)

        assertThat(server.rangeHeaders).containsExactly(null, "bytes=$cutAt-").inOrder()
        assertThat(second.isSuccess).isTrue()
        assertThat(second.getOrThrow().length()).isEqualTo(published)
    }

    @Test
    fun `with no published size, any length is accepted as before`() = runBlocking {
        val server = FakeServer(fileBytes = 123_456, announceLength = false)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = null)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(123_456L)
    }

    @Test
    fun `a leftover partial above the ceiling is discarded, not resumed`() = runBlocking {
        val target = target()
        // Sparse, so the test does not write 64 MiB to make it.
        RandomAccessFile(partialOf(target), "rw").use { it.setLength(ceiling + 1) }
        val server = FakeServer(fileBytes = published, announceLength = true, honourRange = true)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(server.rangeHeaders).containsExactly(null)
        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published)
    }

    @Test
    fun `a leftover partial larger than the published size but under the ceiling is resumed`() = runBlocking {
        // The archive was republished larger and the first attempt got past the old size.
        val target = target()
        val larger = published + 50_000
        partialOf(target).writeBytes(ByteArray(published.toInt() + 10) { ((it % 251)).toByte() })
        val server = FakeServer(fileBytes = larger, announceLength = true, honourRange = true)

        val result = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(larger), expectedSize = published)

        assertThat(server.rangeHeaders).containsExactly("bytes=${published + 10}-")
        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(larger)
    }

    @Test
    fun `a pinned checksum is still verified, and a mismatch deletes the partial`() = runBlocking {
        val server = FakeServer(fileBytes = published, announceLength = true, etag = "\"v1\"")
        val target = target()

        val wrong = MapDownloader(server.client())
            .download(url, target, expectedSha256 = "00".repeat(32), expectedSize = published)
        assertThat(wrong.isFailure).isTrue()
        assertThat(wrong.exceptionOrNull()!!.message).contains("checksum mismatch")
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()

        val right = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)
        assertThat(right.isSuccess).isTrue()
    }

    @Test
    fun `the ceiling is half again, with a 64 MiB floor, and never overflows`() {
        val mib = 1024L * 1024
        assertThat(MapDownloader.ceilingFor(published)).isEqualTo(published + 64 * mib)
        assertThat(MapDownloader.ceilingFor(128 * mib)).isEqualTo(192 * mib)
        assertThat(MapDownloader.ceilingFor(242_851_824)).isEqualTo(242_851_824 + 121_425_912)
        assertThat(MapDownloader.ceilingFor(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE)

        assertThat(MapDownloader.exceedsCeiling(Long.MAX_VALUE, null)).isFalse()
        assertThat(MapDownloader.exceedsCeiling(ceiling, published)).isFalse()
        assertThat(MapDownloader.exceedsCeiling(ceiling + 1, published)).isTrue()
    }

    @Test
    fun `short means more than one percent, and at least 64 KiB, under the published size`() {
        assertThat(MapInstaller.isShortOfPublished(10, null)).isFalse()
        // Small package: the 64 KiB floor applies.
        assertThat(MapInstaller.isShortOfPublished(published - 65_536, published)).isFalse()
        assertThat(MapInstaller.isShortOfPublished(published - 65_537, published)).isTrue()
        // Large package: one percent applies.
        assertThat(MapInstaller.isShortOfPublished(99_000_000, 100_000_000)).isFalse()
        assertThat(MapInstaller.isShortOfPublished(98_999_999, 100_000_000)).isTrue()
        // Larger is never short.
        assertThat(MapInstaller.isShortOfPublished(published * 3, published)).isFalse()
    }

    // ── A finished part, and a 416 ────────────────────────────────────────────────────

    @Test
    fun `a complete leftover part answered 416 is returned without downloading again`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(patternBytes(published.toInt()))
        val server = FakeServer(fileBytes = published, announceLength = true, honourRange = true)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published)
        assertThat(server.rangeHeaders).containsExactly("bytes=$published-")
        assertThat(server.bytesPulled).isEqualTo(0L)
    }

    @Test
    fun `a complete leftover part answered 416 still has a pinned checksum checked`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(patternBytes(published.toInt()))
        validatorOf(target).writeText("\"v1\"")
        val server = FakeServer(fileBytes = published, announceLength = true, honourRange = true, etag = "\"v1\"")

        val right = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)
        assertThat(right.isSuccess).isTrue()
        assertThat(server.bytesPulled).isEqualTo(0L)
        // Handed on: no validator is left behind.
        assertThat(validatorOf(target).exists()).isFalse()

        validatorOf(target).writeText("\"v1\"")
        val wrong = MapDownloader(server.client())
            .download(url, target, expectedSha256 = "00".repeat(32), expectedSize = published)
        assertThat(wrong.isFailure).isTrue()
        assertThat(wrong.exceptionOrNull()!!.message).contains("checksum mismatch")
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()
        assertThat(server.bytesPulled).isEqualTo(0L)
    }

    @Test
    fun `with no published size a leftover part answered 416 is the finished download`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(patternBytes(1_000))
        val server = FakeServer(fileBytes = 1_000, announceLength = true, honourRange = true)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = null)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(1_000L)
        assertThat(server.bytesPulled).isEqualTo(0L)
    }

    @Test
    fun `a short part answered 416 is discarded and the whole file downloaded once`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(ByteArray(100_000))
        validatorOf(target).writeText("\"old\"")
        val server = FakeServer(fileBytes = published, announceLength = true, honourRange = true, refuseRanges = true)

        val result = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(server.rangeHeaders).containsExactly("bytes=100000-", null).inOrder()
        assertThat(server.ifRangeHeaders).containsExactly("\"old\"", null).inOrder()
        assertThat(server.bytesPulled).isEqualTo(published)
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test
    fun `a 416 on the fresh attempt is reported, with no second restart`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(ByteArray(100_000))
        val server = FakeServer(fileBytes = published, announceLength = true, alwaysStatus = 416)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat((result.exceptionOrNull() as MapDownloader.MapHttpException).statusCode).isEqualTo(416)
        assertThat(server.rangeHeaders).containsExactly("bytes=100000-", null).inOrder()
    }

    @Test
    fun `a 416 with no part is the HTTP error as before`() = runBlocking<Unit> {
        val server = FakeServer(fileBytes = published, announceLength = true, alwaysStatus = 416)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat((result.exceptionOrNull() as MapDownloader.MapHttpException).statusCode).isEqualTo(416)
        assertThat(server.rangeHeaders).containsExactly(null)
    }

    // ── Validators: no splicing a new file onto an old part ───────────────────────────

    @Test
    fun `a resume with the same validator is appended to the part`() = runBlocking {
        val cutAt = 200_000L
        val server = FakeServer(fileBytes = published, announceLength = false, honourRange = true, endAt = cutAt, etag = "\"v1\"")
        val target = target()

        assertThat(MapDownloader(server.client()).download(url, target, expectedSize = published).isFailure).isTrue()
        assertThat(validatorOf(target).readText()).isEqualTo("\"v1\"")

        server.endAt = null
        val result = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(server.rangeHeaders).containsExactly(null, "bytes=$cutAt-").inOrder()
        assertThat(server.ifRangeHeaders).containsExactly(null, "\"v1\"").inOrder()
        assertThat(server.bytesPulled).isEqualTo(published)
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test
    fun `a republished file replaces the part whole, and its validator replaces the saved one`() = runBlocking {
        val cutAt = 200_000L
        val server = FakeServer(fileBytes = published, announceLength = false, honourRange = true, endAt = cutAt, etag = "\"v1\"")
        val target = target()
        assertThat(MapDownloader(server.client()).download(url, target, expectedSize = published).isFailure).isTrue()

        // Republished: different bytes, a new ETag. This attempt is cut short too, so what was
        // saved can be looked at.
        server.seed = 7
        server.etag = "\"v2\""
        val second = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(second.isFailure).isTrue()
        assertThat(server.ifRangeHeaders.last()).isEqualTo("\"v1\"")
        assertThat(validatorOf(target).readText()).isEqualTo("\"v2\"")
        assertThat(partialOf(target).readBytes()).isEqualTo(patternBytes(cutAt.toInt(), seed = 7))

        server.endAt = null
        val third = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published, seed = 7), expectedSize = published)

        assertThat(third.isSuccess).isTrue()
        assertThat(server.ifRangeHeaders.last()).isEqualTo("\"v2\"")
        assertThat(server.rangeHeaders.last()).isEqualTo("bytes=$cutAt-")
    }

    @Test
    fun `a weak ETag falls back to Last-Modified`() = runBlocking {
        val date = "Tue, 01 Dec 2026 10:00:00 GMT"
        val server = FakeServer(
            fileBytes = published, announceLength = false, honourRange = true, endAt = 200_000,
            etag = "W/\"v1\"", lastModified = date,
        )
        val target = target()

        MapDownloader(server.client()).download(url, target, expectedSize = published)
        assertThat(validatorOf(target).readText()).isEqualTo(date)

        server.endAt = null
        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(server.ifRangeHeaders.last()).isEqualTo(date)
        assertThat(server.bytesPulled).isEqualTo(published)
    }

    @Test
    fun `with neither validator a resume sends no If-Range`() = runBlocking {
        val server = FakeServer(
            fileBytes = published, announceLength = false, honourRange = true, endAt = 200_000, etag = "W/\"v1\"",
        )
        val target = target()

        MapDownloader(server.client()).download(url, target, expectedSize = published)
        assertThat(validatorOf(target).exists()).isFalse()

        server.endAt = null
        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(server.rangeHeaders.last()).isEqualTo("bytes=200000-")
        assertThat(server.ifRangeHeaders.last()).isNull()
    }

    @Test
    fun `a part with no validator file resumes with a plain Range, as before`() = runBlocking<Unit> {
        val target = target()
        partialOf(target).writeBytes(patternBytes(200_000))
        val server = FakeServer(fileBytes = published, announceLength = true, honourRange = true, etag = "\"v1\"")

        val result = MapDownloader(server.client())
            .download(url, target, expectedSha256 = sha256OfPattern(published), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(server.rangeHeaders).containsExactly("bytes=200000-")
        assertThat(server.ifRangeHeaders).containsExactly(null)
    }

    @Test
    fun `the validator goes with the part when the server ignores the Range`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(patternBytes(200_000))
        validatorOf(target).writeText("\"v1\"")
        // No Range support and no validator: the part is discarded, and so is its validator.
        val server = FakeServer(fileBytes = published, announceLength = false, endAt = 150_000)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(partialOf(target).length()).isEqualTo(150_000L)
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test
    fun `the validator goes with the part when the announced total passes the ceiling`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(patternBytes(200_000))
        validatorOf(target).writeText("\"v1\"")
        val server = FakeServer(
            fileBytes = published, announceLength = true, announcedLength = ceiling, honourRange = true, etag = "\"v1\"",
        )

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test
    fun `the validator goes with a stale part above the ceiling, and with discardPartial`() = runBlocking {
        val target = target()
        RandomAccessFile(partialOf(target), "rw").use { it.setLength(ceiling + 1) }
        validatorOf(target).writeText("\"v1\"")
        // Fails after the stale part is gone, so what is left can be inspected.
        val server = FakeServer(fileBytes = published, announceLength = true, alwaysStatus = 500)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(server.rangeHeaders).containsExactly(null)
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()

        partialOf(target).writeBytes(ByteArray(10))
        validatorOf(target).writeText("\"v1\"")
        MapDownloader(server.client()).discardPartial(target)
        assertThat(partialOf(target).exists()).isFalse()
        assertThat(validatorOf(target).exists()).isFalse()
    }

    @Test
    fun `strong validator choice`() {
        assertThat(MapDownloader.strongValidatorOf("\"a\"", "date")).isEqualTo("\"a\"")
        assertThat(MapDownloader.strongValidatorOf("W/\"a\"", "date")).isEqualTo("date")
        assertThat(MapDownloader.strongValidatorOf("W/\"a\"", null)).isNull()
        assertThat(MapDownloader.strongValidatorOf(null, null)).isNull()
        assertThat(MapDownloader.strongValidatorOf(" ", " ")).isNull()
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────────────

    private fun target(): File = File(folder.newFolder(), "au-all.pmtiles")

    private fun partialOf(target: File) = File(target.parentFile, target.name + MapDownloader.PART_SUFFIX)

    private fun validatorOf(target: File) =
        File(target.parentFile, target.name + MapDownloader.PART_SUFFIX + MapDownloader.VALIDATOR_SUFFIX)

    private fun patternBytes(length: Int, seed: Int = 0) = ByteArray(length) { ((it + seed) % 251).toByte() }

    /**
     * Serves a file of [fileBytes] bytes of a repeating pattern (byte i is (i + [seed]) mod 251).
     *
     * With [announceLength] the response carries a Content-Length of [announcedLength] (by default
     * the true length of what is sent). With [honourRange] a `Range: bytes=N-` request is answered
     * 206 from offset N, or 416 when N is at or past the end; otherwise every request is answered
     * 200 from zero. An `If-Range` that does not match the file's current validator gets the whole
     * file (200), as HTTP specifies. When [endAt] is set the body ends cleanly at that offset of
     * the file, like a connection closed early. [refuseRanges] answers every Range request 416;
     * [alwaysStatus] answers every request with that status and no body.
     *
     * [seed], [etag] and [lastModified] can be changed between calls to model a republished file.
     */
    private class FakeServer(
        @Volatile var fileBytes: Long,
        private val announceLength: Boolean,
        private val announcedLength: Long? = null,
        private val honourRange: Boolean = false,
        @Volatile var endAt: Long? = null,
        @Volatile var seed: Int = 0,
        @Volatile var etag: String? = null,
        @Volatile var lastModified: String? = null,
        @Volatile var refuseRanges: Boolean = false,
        @Volatile var alwaysStatus: Int? = null,
    ) {
        @Volatile var bytesPulled = 0L
        val rangeHeaders = mutableListOf<String?>()
        val ifRangeHeaders = mutableListOf<String?>()

        /** What an If-Range must equal for a Range to be honoured: a strong ETag, else the date. */
        private fun currentValidator(): String? =
            etag?.takeIf { !it.startsWith("W/") } ?: lastModified

        private fun empty(chain: Interceptor.Chain, code: Int): Response = Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Status $code")
            .body(Buffer().asResponseBody(null, 0))
            .build()

        fun client(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val range = chain.request().header("Range")
                val ifRange = chain.request().header("If-Range")
                rangeHeaders += range
                ifRangeHeaders += ifRange
                alwaysStatus?.let { return@Interceptor empty(chain, it) }
                if (range != null && refuseRanges) return@Interceptor empty(chain, 416)
                val validatorMatches = ifRange == null || ifRange == currentValidator()
                val from = if (honourRange && range != null && validatorMatches) {
                    range.removePrefix("bytes=").removeSuffix("-").toLong()
                } else {
                    0L
                }
                if (from > 0 && from >= fileBytes) return@Interceptor empty(chain, 416)
                val until = minOf(fileBytes, endAt ?: Long.MAX_VALUE)
                val phase = seed
                val source = object : Source {
                    private var position = from
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (position >= until) return -1
                        val n = minOf(byteCount, until - position, READ_CHUNK).toInt()
                        val start = ((position + phase) % 251).toInt()
                        sink.write(PATTERN, start, n)
                        position += n
                        bytesPulled += n
                        return n.toLong()
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }
                val partial = from > 0
                val length = if (announceLength) announcedLength ?: (until - from) else -1L
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(if (partial) 206 else 200)
                    .message(if (partial) "Partial Content" else "OK")
                    .apply {
                        etag?.let { header("ETag", it) }
                        lastModified?.let { header("Last-Modified", it) }
                    }
                    .body(source.buffer().asResponseBody(null, length))
                    .build()
            })
            .build()
    }

    private fun sha256OfPattern(length: Long, seed: Int = 0): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (i in 0 until length) digest.update((((i + seed) % 251).toInt()).toByte())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** The fake body hands out at most this much per read, like a network segment. */
        const val READ_CHUNK = 8_192L

        /** The pattern, long enough to copy any chunk from any phase of it in one write. */
        val PATTERN = ByteArray(READ_CHUNK.toInt() + 251) { (it % 251).toByte() }
    }
}
