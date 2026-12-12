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
        val server = FakeServer(fileBytes = ceiling + 1, announceLength = false)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).contains("ceiling")
        assertThat(server.bytesPulled).isAtMost(ceiling + READ_CHUNK)
        assertThat(partialOf(target).exists()).isFalse()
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
        val server = FakeServer(fileBytes = published, announceLength = true)
        val target = target()

        val wrong = MapDownloader(server.client())
            .download(url, target, expectedSha256 = "00".repeat(32), expectedSize = published)
        assertThat(wrong.isFailure).isTrue()
        assertThat(wrong.exceptionOrNull()!!.message).contains("checksum mismatch")
        assertThat(partialOf(target).exists()).isFalse()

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

    // ── Fixtures ──────────────────────────────────────────────────────────────────────

    private fun target(): File = File(folder.newFolder(), "au-all.pmtiles")

    private fun partialOf(target: File) = File(target.parentFile, target.name + MapDownloader.PART_SUFFIX)

    /**
     * Serves a file of [fileBytes] bytes of a repeating pattern (byte i is i mod 251).
     *
     * With [announceLength] the response carries a Content-Length of [announcedLength] (by default
     * the true length of what is sent). With [honourRange] a `Range: bytes=N-` request is answered
     * 206 from offset N; otherwise every request is answered 200 from zero. When [endAt] is set
     * the body ends cleanly at that offset of the file, like a connection closed early.
     */
    private class FakeServer(
        private val fileBytes: Long,
        private val announceLength: Boolean,
        private val announcedLength: Long? = null,
        private val honourRange: Boolean = false,
        @Volatile var endAt: Long? = null,
    ) {
        @Volatile var bytesPulled = 0L
        val rangeHeaders = mutableListOf<String?>()

        fun client(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val range = chain.request().header("Range")
                rangeHeaders += range
                val from = if (honourRange && range != null) {
                    range.removePrefix("bytes=").removeSuffix("-").toLong()
                } else {
                    0L
                }
                val until = minOf(fileBytes, endAt ?: Long.MAX_VALUE)
                val source = object : Source {
                    private var position = from
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (position >= until) return -1
                        val n = minOf(byteCount, until - position, READ_CHUNK).toInt()
                        val start = (position % 251).toInt()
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
                    .body(source.buffer().asResponseBody(null, length))
                    .build()
            })
            .build()
    }

    private fun sha256OfPattern(length: Long): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (i in 0 until length) digest.update(((i % 251).toInt()).toByte())
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private companion object {
        /** The fake body hands out at most this much per read, like a network segment. */
        const val READ_CHUNK = 8_192L

        /** The pattern, long enough to copy any chunk from any phase of it in one write. */
        val PATTERN = ByteArray(READ_CHUNK.toInt() + 251) { (it % 251).toByte() }
    }
}
