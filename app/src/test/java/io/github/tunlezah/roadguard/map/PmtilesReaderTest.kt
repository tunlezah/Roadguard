package io.github.tunlezah.roadguard.map

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

/**
 * The tile reader and the places decoder, against an archive built by hand.
 *
 * A real archive is hundreds of megabytes; every structure that matters here -- the header, a
 * root directory with a run-length entry and a leaf pointer, a leaf directory, gzipped tiles and
 * a vector tile with a `places` layer -- fits in a few kilobytes when written from the spec. The
 * encoders below are the spec read forwards, the reader is it read backwards, and the two meeting
 * in the middle is the test. Pure JVM: no Robolectric, `android.util.Log` returns defaults.
 */
class PmtilesReaderTest {

    @get:Rule val folder = TemporaryFolder()

    // ── Tile ids and coordinates ──────────────────────────────────────────────────────

    @Test
    fun `tile ids follow the PMTiles spec`() {
        // From the specification's worked examples.
        assertThat(PmtilesReader.tileId(0, 0, 0)).isEqualTo(0L)
        assertThat(PmtilesReader.tileId(1, 0, 0)).isEqualTo(1L)
        assertThat(PmtilesReader.tileId(1, 0, 1)).isEqualTo(2L)
        assertThat(PmtilesReader.tileId(1, 1, 1)).isEqualTo(3L)
        assertThat(PmtilesReader.tileId(1, 1, 0)).isEqualTo(4L)
        assertThat(PmtilesReader.tileId(2, 0, 0)).isEqualTo(5L)
        // Zoom 12 starts after all 5,592,405 tiles of zooms 0..11.
        assertThat(PmtilesReader.tileId(12, 0, 0)).isEqualTo(5_592_405L)
    }

    @Test
    fun `tile ids are unique within a zoom level`() {
        val ids = (0 until 8).flatMap { x -> (0 until 8).map { y -> PmtilesReader.tileId(3, x, y) } }

        assertThat(ids.toSet()).hasSize(64)
        assertThat(ids.min()).isEqualTo(PmtilesReader.tileId(3, 0, 0))
    }

    @Test
    fun `Braddon lands in the expected zoom-12 tile and round-trips through the bounds`() {
        // Worked out by hand from the Web Mercator formulas: floor((149.1357+180)/360*4096) and
        // floor((1 - ln(tan φ + sec φ)/π)/2*4096) for φ = -35.2708°.
        val z = 12
        val x = PmtilesReader.tileX(149.1357, z)
        val y = PmtilesReader.tileY(-35.2708, z)

        assertThat(x).isEqualTo(3744)
        assertThat(y).isEqualTo(2477)
        assertThat(PmtilesReader.longitudeOf(z, x, 0.0)).isAtMost(149.1357)
        assertThat(PmtilesReader.longitudeOf(z, x + 1, 0.0)).isAtLeast(149.1357)
        assertThat(PmtilesReader.latitudeOf(z, y, 0.0)).isAtLeast(-35.2708)
        assertThat(PmtilesReader.latitudeOf(z, y, 1.0)).isAtMost(-35.2708)
    }

    // ── The header ────────────────────────────────────────────────────────────────────

    @Test
    fun `the header carries the archive's stated coverage`() {
        val stated = MapBounds(minLon = 140.9, minLat = -37.6, maxLon = 153.7, maxLat = -28.1)
        val withBounds = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            bounds = stated,
        )

        PmtilesReader.open(withBounds)!!.use { reader ->
            val bounds = reader.header.bounds!!
            assertThat(bounds.minLon).isWithin(1e-6).of(140.9)
            assertThat(bounds.minLat).isWithin(1e-6).of(-37.6)
            assertThat(bounds.maxLon).isWithin(1e-6).of(153.7)
            assertThat(bounds.maxLat).isWithin(1e-6).of(-28.1)
            assertThat(reader.header.maxZoom).isEqualTo(12)
        }
    }

    @Test
    fun `an archive that states no coverage has no bounds`() {
        val withoutBounds = archive(tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))))

        PmtilesReader.open(withoutBounds)!!.use { reader ->
            assertThat(reader.header.bounds).isNull()
        }
    }

    // ── Reading an archive ────────────────────────────────────────────────────────────

    @Test
    fun `reads a tile through the root directory and decodes its places`() {
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon, canberra))),
        )

        val reader = PmtilesReader.open(archive)!!
        val bytes = reader.tile(12, bx, by)
        assertThat(bytes).isNotNull()
        val places = VectorTileDecoder.places(bytes!!, 12, bx, by)
        reader.close()

        assertThat(places.map { it.name }).containsExactly("Braddon", "Canberra")
        val decoded = places.first { it.name == "Braddon" }
        assertThat(decoded.kind).isEqualTo("neighbourhood")
        assertThat(decoded.kindDetail).isEqualTo("suburb")
        assertThat(decoded.latitude).isWithin(0.001).of(braddon.latitude)
        assertThat(decoded.longitude).isWithin(0.001).of(braddon.longitude)
        assertThat(places.first { it.name == "Canberra" }.population).isEqualTo(466_566L)
    }

    @Test
    fun `reads a tile through a leaf directory`() {
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            useLeaf = true,
        )

        val reader = PmtilesReader.open(archive)!!
        val places = VectorTileDecoder.places(reader.tile(12, bx, by)!!, 12, bx, by)
        reader.close()

        assertThat(places.map { it.name }).containsExactly("Braddon")
    }

    @Test
    fun `a run-length entry serves every tile in its run`() {
        val same = placesTile(8, 234, 154, listOf(canberra))
        val archive = archive(
            tiles = mapOf(Triple(8, 234, 154) to same),
            runLength = 3,
        )

        val reader = PmtilesReader.open(archive)!!
        val first = PmtilesReader.tileId(8, 234, 154)
        // The two tile ids after the first in Hilbert order are covered by the same entry.
        assertThat(reader.tile(8, 234, 154)).isNotNull()
        assertThat(reader.tileByIdForTest(first + 2)).isNotNull()
        assertThat(reader.tileByIdForTest(first + 3)).isNull()
        reader.close()
    }

    @Test
    fun `an absent tile is null, not an error`() {
        val archive = archive(tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))))

        val reader = PmtilesReader.open(archive)!!
        assertThat(reader.tile(12, 100, 100)).isNull()
        assertThat(reader.tile(14, bx, by)).isNull() // beyond max zoom
        reader.close()
    }

    @Test
    fun `a file that is not PMTiles does not open`() {
        val junk = folder.newFile("junk.pmtiles").apply { writeBytes(ByteArray(300) { 7 }) }

        assertThat(PmtilesReader.open(junk)).isNull()
    }

    @Test
    fun `the decoder skips layers it was not asked for and non-point features`() {
        val tile = tileWithLayers(
            listOf(
                layer("roads", listOf(feature(type = 2, tags = emptyList(), geometry = listOf(9, 0, 0, 18, 10, 10)))),
                layer("places", listOf(pointFeature(braddon, 12, bx, by))),
            ),
        )

        val places = VectorTileDecoder.places(tile, 12, bx, by)

        assertThat(places.map { it.name }).containsExactly("Braddon")
    }

    // ── Hostile compression ───────────────────────────────────────────────────────────

    @Test
    fun `bounded inflation returns data up to the limit and refuses one byte more`() {
        val exact = gzippedZeros(4_096)

        assertThat(BoundedGzip.inflate(exact, 4_096)).hasLength(4_096)
        assertThrows(IOException::class.java) { BoundedGzip.inflate(exact, 4_095) }
    }

    @Test
    fun `a gzip bomb tile is refused instead of inflated`() {
        // A tile that inflates one byte past the ceiling. It is about 65 KB on disk -- gzip shrinks
        // zeros roughly a thousand to one -- which is the whole point of a bomb, and why the bytes
        // are generated here rather than committed.
        val bomb = gzippedZeros(PmtilesReader.MAX_INFLATED_BLOCK_BYTES + 1)
        val archive = archive(tiles = mapOf(Triple(12, bx, by) to bomb), tilesAlreadyGzipped = true)

        PmtilesReader.open(archive)!!.use { reader ->
            assertThrows(IOException::class.java) { reader.tile(12, bx, by) }
        }
    }

    @Test
    fun `a gzip bomb directory is refused instead of inflated`() {
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            rootOverride = gzippedZeros(PmtilesReader.MAX_INFLATED_BLOCK_BYTES + 1),
        )

        PmtilesReader.open(archive)!!.use { reader ->
            assertThrows(IOException::class.java) { reader.tile(12, bx, by) }
        }
    }

    // ── Hostile counts ────────────────────────────────────────────────────────────────

    @Test
    fun `a packed field at the value cap still decodes`() {
        // A point whose geometry carries the place and then padding up to exactly the cap: the
        // decoder reads only the first three values, so the place comes back.
        val tile = tileWithLayers(listOf(layer("places", listOf(pointFeature(braddon, 12, bx, by)))))
        val padded = tileWithLayers(
            listOf(layer("places", listOf(pointFeatureWithGeometryPadding(braddon, VectorTileDecoder.MAX_PACKED_VALUES - 3)))),
        )

        assertThat(VectorTileDecoder.places(tile, 12, bx, by).map { it.name }).containsExactly("Braddon")
        assertThat(VectorTileDecoder.places(padded, 12, bx, by).map { it.name }).containsExactly("Braddon")
    }

    @Test
    fun `a packed field one value over the cap is refused`() {
        val tile = tileWithLayers(
            listOf(layer("places", listOf(pointFeatureWithGeometryPadding(braddon, VectorTileDecoder.MAX_PACKED_VALUES - 2)))),
        )

        val thrown = assertThrows(IOException::class.java) { VectorTileDecoder.places(tile, 12, bx, by) }
        assertThat(thrown.message).contains("exceeds")
    }

    @Test
    fun `a directory claiming more entries than its bytes can hold is refused before allocating`() {
        // Four bytes claiming the absolute cap's worth of entries. Each entry needs at least four
        // bytes, so this is refused on the byte count alone.
        val claim = ByteArrayOutputStream().also { varint(it, 1_000_000) }.toByteArray() + ByteArray(1)
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            rootOverride = gzip(claim),
        )

        PmtilesReader.open(archive)!!.use { reader ->
            val thrown = assertThrows(IOException::class.java) { reader.tile(12, bx, by) }
            assertThat(thrown.message).contains("implausible directory size")
        }
    }

    @Test
    fun `a directory over the absolute entry cap is refused even when its bytes could hold it`() {
        val count = 1_000_001L
        val claim = ByteArrayOutputStream().also { out ->
            varint(out, count)
            out.write(ByteArray((count * 4).toInt()))
        }.toByteArray()
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            rootOverride = gzip(claim),
        )

        PmtilesReader.open(archive)!!.use { reader ->
            val thrown = assertThrows(IOException::class.java) { reader.tile(12, bx, by) }
            assertThat(thrown.message).contains("implausible directory size")
        }
    }

    @Test
    fun `a directory whose count exactly fills its bytes is not refused for its size`() {
        // Three entries of four one-byte varints after a one-byte count: 13 bytes, and 3 <= 13 / 4.
        // The entries are nonsense, so the read fails later -- but not on the size check.
        val claim = ByteArrayOutputStream().also { out ->
            varint(out, 3)
            out.write(ByteArray(12))
        }.toByteArray()
        val archive = archive(
            tiles = mapOf(Triple(12, bx, by) to placesTile(12, bx, by, listOf(braddon))),
            rootOverride = gzip(claim),
        )

        PmtilesReader.open(archive)!!.use { reader ->
            val thrown = runCatching { reader.tile(12, bx, by) }.exceptionOrNull()
            assertThat(thrown?.message.orEmpty()).doesNotContain("implausible directory size")
        }
    }

    /** A point feature for [place] whose geometry has [padding] extra one-byte values after the point. */
    private fun pointFeatureWithGeometryPadding(place: PlacePoint, padding: Int): ByteArray {
        val n = (1 shl 12).toDouble()
        val fx = (place.longitude + 180.0) / 360.0 * n - bx
        val radians = Math.toRadians(place.latitude)
        val fy = (1.0 - Math.log(Math.tan(radians) + 1.0 / Math.cos(radians)) / Math.PI) / 2.0 * n - by
        val moveTo = (1 or (1 shl 3)).toLong()
        return feature(
            type = 1,
            tags = listOf(0, valueIndex(place.name), 1, valueIndex(place.kind), 2, valueIndex(place.kindDetail ?: ""), 3, valueIndex(place.population.toString())),
            geometry = listOf(moveTo, zigzag(Math.round(fx * 4096)), zigzag(Math.round(fy * 4096))) + List(padding) { 0L },
        )
    }

    /** [count] zero bytes, gzipped, without ever holding the uncompressed bytes in memory. */
    private fun gzippedZeros(count: Long): ByteArray = ByteArrayOutputStream().also { buffer ->
        GZIPOutputStream(buffer).use { gz ->
            val chunk = ByteArray(64 * 1024)
            var left = count
            while (left > 0) {
                val n = minOf(left, chunk.size.toLong()).toInt()
                gz.write(chunk, 0, n)
                left -= n
            }
        }
    }.toByteArray()

    // ── Fixtures ──────────────────────────────────────────────────────────────────────

    private val braddon = PlacePoint("Braddon", "neighbourhood", "suburb", 0, -35.2708, 149.1357)
    private val canberra = PlacePoint("Canberra", "locality", "city", 466_566, -35.2965, 149.1013)

    /** The zoom-12 tile Braddon falls in; Canberra's point is a few kilometres away in a neighbour. */
    private val bx = PmtilesReader.tileX(braddon.longitude, 12)
    private val by = PmtilesReader.tileY(braddon.latitude, 12)

    private fun PmtilesReader.tileByIdForTest(tileId: Long): ByteArray? {
        // The public API takes z/x/y; walk zoom 8 to find the coordinates of this id.
        for (x in 0 until 256) for (y in 0 until 256) if (PmtilesReader.tileId(8, x, y) == tileId) return tile(8, x, y)
        return null
    }

    /** Writes a PMTiles v3 archive: header, root directory, (optional) leaf directory, tile data. */
    private fun archive(
        tiles: Map<Triple<Int, Int, Int>, ByteArray>,
        useLeaf: Boolean = false,
        runLength: Long = 1,
        bounds: MapBounds? = null,
        tilesAlreadyGzipped: Boolean = false,
        rootOverride: ByteArray? = null,
    ): File {
        val tileData = ByteArrayOutputStream()
        val entries = tiles.entries
            .map { (zxy, bytes) ->
                PmtilesReader.tileId(zxy.first, zxy.second, zxy.third) to (if (tilesAlreadyGzipped) bytes else gzip(bytes))
            }
            .sortedBy { it.first }
            .map { (id, gz) ->
                val offset = tileData.size().toLong()
                tileData.write(gz)
                Entry(id, runLength, gz.size.toLong(), offset)
            }
        val leafBytes: ByteArray
        val rootBytes: ByteArray
        if (rootOverride != null) {
            leafBytes = ByteArray(0)
            rootBytes = rootOverride
        } else if (useLeaf) {
            leafBytes = gzip(directory(entries))
            rootBytes = gzip(directory(listOf(Entry(entries.first().tileId, 0, leafBytes.size.toLong(), 0))))
        } else {
            leafBytes = ByteArray(0)
            rootBytes = gzip(directory(entries))
        }
        val metadata = gzip("""{"vector_layers":[{"id":"places"}]}""".toByteArray())

        val rootOffset = 127L
        val metadataOffset = rootOffset + rootBytes.size
        val leafOffset = metadataOffset + metadata.size
        val dataOffset = leafOffset + leafBytes.size

        val header = ByteBuffer.allocate(127).order(ByteOrder.LITTLE_ENDIAN)
        header.put("PMTiles".toByteArray()).put(3)
        header.putLong(rootOffset).putLong(rootBytes.size.toLong())
        header.putLong(metadataOffset).putLong(metadata.size.toLong())
        header.putLong(leafOffset).putLong(leafBytes.size.toLong())
        header.putLong(dataOffset).putLong(tileData.size().toLong())
        header.putLong(tiles.size.toLong()).putLong(entries.size.toLong()).putLong(tiles.size.toLong())
        header.put(1) // clustered
        header.put(2) // internal compression: gzip
        header.put(2) // tile compression: gzip
        header.put(1) // tile type: mvt
        header.put(0) // min zoom
        header.put(12) // max zoom
        // Bounds, in ten-millionths of a degree; all zero when the archive states none.
        header.putInt(((bounds?.minLon ?: 0.0) * 1e7).toInt())
        header.putInt(((bounds?.minLat ?: 0.0) * 1e7).toInt())
        header.putInt(((bounds?.maxLon ?: 0.0) * 1e7).toInt())
        header.putInt(((bounds?.maxLat ?: 0.0) * 1e7).toInt())
        header.put(0).putInt(0).putInt(0) // centre

        val file = folder.newFile("synthetic.pmtiles")
        file.outputStream().use { out ->
            out.write(header.array())
            out.write(rootBytes)
            out.write(metadata)
            out.write(leafBytes)
            out.write(tileData.toByteArray())
        }
        return file
    }

    private class Entry(val tileId: Long, val runLength: Long, val length: Long, val offset: Long)

    private fun directory(entries: List<Entry>): ByteArray {
        val out = ByteArrayOutputStream()
        varint(out, entries.size.toLong())
        var last = 0L
        for (e in entries) {
            varint(out, e.tileId - last)
            last = e.tileId
        }
        entries.forEach { varint(out, it.runLength) }
        entries.forEach { varint(out, it.length) }
        entries.forEachIndexed { i, e ->
            // The spec's shorthand: 0 means "immediately after the previous entry".
            val contiguous = i > 0 && e.offset == entries[i - 1].offset + entries[i - 1].length
            varint(out, if (contiguous) 0L else e.offset + 1)
        }
        return out.toByteArray()
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { buffer ->
        GZIPOutputStream(buffer).use { it.write(bytes) }
    }.toByteArray()

    // ── A tiny protobuf encoder for Mapbox Vector Tiles ───────────────────────────────

    private fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val bits = (v and 0x7F).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(bits)
                return
            }
            out.write(bits or 0x80)
        }
    }

    private fun field(out: ByteArrayOutputStream, number: Int, wireType: Int) = varint(out, ((number shl 3) or wireType).toLong())

    private fun bytesField(out: ByteArrayOutputStream, number: Int, payload: ByteArray) {
        field(out, number, 2)
        varint(out, payload.size.toLong())
        out.write(payload)
    }

    private fun stringValue(text: String): ByteArray = ByteArrayOutputStream().also { bytesField(it, 1, text.toByteArray()) }.toByteArray()

    private fun intValue(value: Long): ByteArray = ByteArrayOutputStream().also {
        field(it, 4, 0)
        varint(it, value)
    }.toByteArray()

    private fun zigzag(value: Long): Long = (value shl 1) xor (value shr 63)

    private fun feature(type: Int, tags: List<Int>, geometry: List<Long>): ByteArray = ByteArrayOutputStream().also { out ->
        val packedTags = ByteArrayOutputStream().also { p -> tags.forEach { varint(p, it.toLong()) } }.toByteArray()
        bytesField(out, 2, packedTags)
        field(out, 3, 0)
        varint(out, type.toLong())
        val packedGeometry = ByteArrayOutputStream().also { p -> geometry.forEach { varint(p, it) } }.toByteArray()
        bytesField(out, 4, packedGeometry)
    }.toByteArray()

    /** Keys and values are indexed in the order [placesTile] declares them. */
    private fun pointFeature(place: PlacePoint, z: Int, x: Int, y: Int, extent: Int = 4096): ByteArray {
        // Forward Web Mercator, so the decoder's inverse lands back on the same coordinate. A point
        // outside this tile (Canberra's, beside Braddon's) simply gets a coordinate beyond the
        // extent, which is what a tile buffer holds.
        val n = (1 shl z).toDouble()
        val fx = (place.longitude + 180.0) / 360.0 * n - x
        val radians = Math.toRadians(place.latitude)
        val fy = (1.0 - Math.log(Math.tan(radians) + 1.0 / Math.cos(radians)) / Math.PI) / 2.0 * n - y
        val px = Math.round(fx * extent)
        val py = Math.round(fy * extent)
        val moveTo = (1 or (1 shl 3)).toLong() // command 1, count 1
        return feature(
            type = 1,
            tags = listOf(0, valueIndex(place.name), 1, valueIndex(place.kind), 2, valueIndex(place.kindDetail ?: ""), 3, valueIndex(place.population.toString())),
            geometry = listOf(moveTo, zigzag(px), zigzag(py)),
        )
    }

    /** Value table shared by every feature in a synthesised layer: strings and the population as int. */
    private val values = mutableListOf<Pair<String, ByteArray>>()

    private fun valueIndex(key: String): Int {
        val existing = values.indexOfFirst { it.first == key }
        if (existing >= 0) return existing
        val encoded = key.toLongOrNull()?.let { intValue(it) } ?: stringValue(key)
        values += key to encoded
        return values.size - 1
    }

    private fun layer(name: String, features: List<ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        field(out, 15, 0)
        varint(out, 2) // version
        bytesField(out, 1, name.toByteArray())
        features.forEach { bytesField(out, 2, it) }
        listOf("name", "kind", "kind_detail", "population").forEach { bytesField(out, 3, it.toByteArray()) }
        values.forEach { (_, encoded) -> bytesField(out, 4, encoded) }
        field(out, 5, 0)
        varint(out, 4096)
    }.toByteArray()

    private fun tileWithLayers(layers: List<ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        layers.forEach { bytesField(out, 3, it) }
    }.toByteArray()

    private fun placesTile(z: Int, x: Int, y: Int, places: List<PlacePoint>): ByteArray {
        values.clear()
        val features = places.map { pointFeature(it, z, x, y) }
        return tileWithLayers(listOf(layer("places", features)))
    }
}
