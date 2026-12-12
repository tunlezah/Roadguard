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
import java.security.MessageDigest

/**
 * The downloader against a fake server.
 *
 * The "server" is an OkHttp interceptor that answers every request itself, so nothing touches the
 * network and the test controls exactly what is sent: how many bytes, and whether a Content-Length
 * announces them. The body counts how many bytes the downloader actually pulled, which is how "cut
 * off as soon as it exceeds the published size" is checked rather than assumed.
 *
 * Pure JVM: `android.util.Log` returns defaults in unit tests.
 */
class MapDownloaderTest {

    @get:Rule val folder = TemporaryFolder()

    private val url = "https://example.invalid/au-all.pmtiles"
    private val published = 300_000L

    @Test
    fun `a download of exactly the published size succeeds`() = runBlocking {
        val server = FakeServer(bodyBytes = published, announceLength = true)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = published)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published)
    }

    @Test(timeout = 10_000)
    fun `a server that keeps sending is cut off as soon as it passes the published size`() = runBlocking {
        // No Content-Length and an endless body: only the running count can stop this.
        val server = FakeServer(bodyBytes = Long.MAX_VALUE, announceLength = false)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).contains("more than the published")
        // At most one read past the ceiling is pulled off the wire, and none of it is kept.
        assertThat(server.bytesPulled).isAtMost(published + READ_CHUNK)
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `a server that announces more than the published size is not read at all`() = runBlocking {
        val server = FakeServer(bodyBytes = published + 1, announceLength = true)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(server.bytesPulled).isEqualTo(0L)
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `a server that lies in its Content-Length is still cut off`() = runBlocking {
        // Announces the published size, then keeps going. OkHttp itself would normally refuse the
        // extra bytes on a real connection; the ceiling does not rely on that.
        val server = FakeServer(bodyBytes = published + 200_000, announceLength = true, announcedLength = published)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `a download that ends short of the published size is rejected`() = runBlocking {
        val server = FakeServer(bodyBytes = published - 1, announceLength = false)
        val target = target()

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(result.isFailure).isTrue()
        assertThat(result.exceptionOrNull()!!.message).contains("stopped short")
        assertThat(partialOf(target).exists()).isFalse()
    }

    @Test
    fun `with no published size, any length is accepted as before`() = runBlocking {
        val server = FakeServer(bodyBytes = 123_456, announceLength = false)

        val result = MapDownloader(server.client()).download(url, target(), expectedSize = null)

        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(123_456L)
    }

    @Test
    fun `a leftover partial larger than the published size is discarded, not resumed`() = runBlocking {
        val target = target()
        partialOf(target).writeBytes(ByteArray((published + 10).toInt()))
        val server = FakeServer(bodyBytes = published, announceLength = true)

        val result = MapDownloader(server.client()).download(url, target, expectedSize = published)

        assertThat(server.rangeHeaders).containsExactly(null)
        assertThat(result.isSuccess).isTrue()
        assertThat(result.getOrThrow().length()).isEqualTo(published)
    }

    @Test
    fun `a pinned checksum is still verified when the size matches`() = runBlocking {
        val server = FakeServer(bodyBytes = published, announceLength = true)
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
    fun `the size rules themselves`() {
        assertThat(MapDownloader.exceedsPublishedSize(10, null)).isFalse()
        assertThat(MapDownloader.exceedsPublishedSize(10, 10)).isFalse()
        assertThat(MapDownloader.exceedsPublishedSize(11, 10)).isTrue()

        assertThat(MapDownloader.sizeMismatch(10, null)).isNull()
        assertThat(MapDownloader.sizeMismatch(10, 10)).isNull()
        assertThat(MapDownloader.sizeMismatch(9, 10)).isNotNull()
        assertThat(MapDownloader.sizeMismatch(11, 10)).isNotNull()
    }

    // ── Fixtures ──────────────────────────────────────────────────────────────────────

    private fun target(): File = File(folder.newFolder(), "au-all.pmtiles")

    private fun partialOf(target: File) = File(target.parentFile, target.name + MapDownloader.PART_SUFFIX)

    /**
     * Answers every request with [bodyBytes] bytes of a repeating pattern. With [announceLength]
     * the response carries a Content-Length of [announcedLength] (by default the true length).
     */
    private class FakeServer(
        private val bodyBytes: Long,
        private val announceLength: Boolean,
        private val announcedLength: Long = bodyBytes,
    ) {
        @Volatile var bytesPulled = 0L
        val rangeHeaders = mutableListOf<String?>()

        fun client(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                rangeHeaders += chain.request().header("Range")
                val source = object : Source {
                    private var sent = 0L
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        if (sent >= bodyBytes) return -1
                        val n = minOf(byteCount, bodyBytes - sent, READ_CHUNK)
                        for (i in 0 until n) sink.writeByte(((sent + i) % 251).toInt())
                        sent += n
                        bytesPulled += n
                        return n
                    }
                    override fun timeout(): Timeout = Timeout.NONE
                    override fun close() = Unit
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(source.buffer().asResponseBody(null, if (announceLength) announcedLength else -1L))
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
    }
}
