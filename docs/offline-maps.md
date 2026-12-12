# Offline maps

Roadguard shows a moving map with **no SIM, no mobile data and no Wi-Fi**, anywhere in
Australia. The user is never asked to find, download or copy a map file: the app installs the
map itself on first run, shows progress, survives interruption, and after that never contacts a
tile server again.

The full research trail is in [`research/offline-maps.md`](research/offline-maps.md) (917
lines). This document is the shipped design.

---

## 1. The stack

| Layer | Choice |
| --- | --- |
| Renderer | **MapLibre Native** — `org.maplibre.gl:android-sdk-opengl:13.5.1` |
| Tile container | **PMTiles v3**, a single file, read directly |
| Tile schema | **Protomaps Basemap** (9 vector layers) |
| Data | OpenStreetMap, built with planetiler |
| Source | release assets of `github.com/tunlezah/DashCam`, tag `map-data-v1` |
| Coverage | whole of Australia (zoom 12) and any number of states/territories (zoom 14), installed side by side |
| Glyphs and sprites | **bundled in the APK** as assets |
| Style | **bundled in the APK**, day and night, 18 layers each |

### Why PMTiles and not MBTiles

MapLibre's shipped `libmaplibre.so` contains a complete `PMTilesFileSource` — verified by
`strings` on the actual `.so` in the AAR, which lists the supported URI schemes as `asset://`,
`file://`, `mbtiles://` and `pmtiles://`. PMTiles is a single file with an internal directory,
which means:

* one download, one file, one rename to install — no SQLite database to open, migrate or
  corrupt;
* no per-tile row overhead on a 1.1 GB archive;
* clustered layout, so reading a tile is one seek and one read.

The runtime URI is `pmtiles://file:///<absolute path>`. That is the exact form MapLibre's own
code expects, and `MapStyleProvider` builds it from the installed archive's real path.

### Why the style is bundled

Glyph and sprite requests are the sneaky way an "offline" map stays online: a style that names
`https://…/glyphs/{fontstack}/{range}.pbf` will silently need the network the first time it
draws a label. Roadguard's style therefore names:

```
"glyphs": "asset://map/glyphs/{fontstack}/{range}.pbf"
"sprite": [{ "id": "basics", "url": "asset://map/sprites/basics/sprites" }]
```

Bundled: **24 glyph PBFs** (`noto_sans_regular` and `noto_sans_bold`, 12 Unicode ranges each)
and 4 sprite files, 2.54 MiB in total, fetched verbatim by `tools/fetch_map_assets.py` with
their licences recorded in `app/src/main/assets/map/LICENCES.txt`.

`OfflineManager.setMaximumAmbientCacheSize(0)` and `setPrefetchZoomDelta(0)` complete the
picture: no ambient HTTP cache, no speculative tile fetching.

## 2. Only 18 layers, on purpose

Published vector styles run to 200–324 layers. Roadguard's day and night styles have **18
each**:

```
background  earth  landcover  landuse  water  water-lines  buildings
roads-casing  roads  rail  ferries
boundary-region  boundary-country
road-labels  place-labels-major  place-labels-minor
vehicle-halo  vehicle-dot
```

The reason is the baseline device. The Moto G04's Mali-G57 is an **MP1** part — a *single*
shader core. Every style layer is at least one draw call per tile per frame, and a 300-layer
style on an MP1 GPU is a slideshow that also competes with the video encoder for memory
bandwidth, which is a recording-reliability problem, not just a smoothness problem.

The whole road network collapses into **two** layers (`roads-casing` and `roads`) using a `match`
expression on the schema's `kind` attribute, so width and colour select the hierarchy without a
layer per class.

Two details of this schema shape the style, and both were found by **decoding real tiles from the
published archives**, not by reading a spec:

* **`rail` and `ferry` are `kind` values inside the `roads` layer**, not layers of their own. They
  are filtered out of the two road layers and drawn separately.
* **`earth` is the landmass polygon and `water` carries the ocean.** So the background is painted
  water-colour, `earth` paints land over it, and `water` paints coastline and lakes back over that.
  A missing tile therefore reads as sea rather than as a hole.

The `kind` values the style filters on, counted from a Sydney CBD tile at zoom 14:

| Layer | Values present |
| --- | --- |
| `roads` | `path` 281, `minor_road` 161, `major_road` 52, `highway` 37, `rail` 30, `ferry` 20, `other` 15 |
| `water` | `water`, `river`, `lake`, `bay`, `stream`, `ocean` |
| `earth` | `earth`, `cliff` |
| `landuse` | `park`, `residential`, `commercial`, `industrial`, `grass`, `wood`, `scrub`, … (24 kinds) |
| `places` | `city`, `suburb`, `locality`, `neighbourhood`, `region` |
| `boundaries` | `country`, `region`, `county` |

`medium_road` is filtered for too. It appears in the schema but in none of the tiles sampled, and
including a kind that is absent costs nothing while omitting one that appears would silently drop
roads.

`tools/generate_map_styles.py` generates both styles from one description, so day and night
cannot drift apart.

### The archive also names trips

The `places` layer the style draws is read a second time, by Roadguard's own code rather than by
MapLibre, to name the two ends of every trip in the gallery. `map/PmtilesReader.kt` walks the
archive's directories to fetch single tiles and `map/VectorTileDecoder.kt` decodes only the
`places` layer out of them. Decoding real tiles from the published archives showed that even the
zoom-12 whole-of-Australia archive carries suburb points in its deepest tiles, so suburb-level
names need no change of package. See [`trips-and-tracks.md`](trips-and-tracks.md).

## 3. Installation

```
first run ─► catalogue (assets/map_packages.json)
                │
                ├─ storage budget check (same reserve the recorder uses)
                │
                ├─ download to <name>.part  ── resumable, progress, pause, cancel
                │       ├─ size ceiling: published size + half again (at least 64 MiB more)
                │       └─ SHA-256 verified when the catalogue pins one (none does)
                │
                ├─ structural verify: plausible size, published size, magic bytes,
                │       PMTiles v3 header, vector tile type, usable zoom range, and
                │       every source-layer the bundled style draws
                │
                ├─ install: rename into a fresh directory
                │
                └─ write .roadguard-installed marker LAST
```

Properties that follow from that order:

* **The download only ever writes a `.part` file.** A crash leaves either the previous good
  install or a resumable partial — never a half-installed map the renderer would fail on.
* **The marker is written last**, and the marker is what `MapRepository` treats as "installed".
  There is no state in which the app believes it has a map it does not have.
* **`fd.sync()` before the file is considered complete**, so an unflushed tail cannot fail
  verification on the next start for a reason the user could not act on.
* **The published size is a ceiling, not an exact figure.** The archive can be republished by
  its own workflow, so its bytes may legitimately differ from what an installed build's catalogue
  says; an exact match would make every installed build fail every map install after the first
  republish. The ceiling is the published size plus half as much again, and never less than
  64 MiB more (`MapDownloader.ceilingFor`). A stale partial file above it, a server that
  announces a size above it, or a stream that passes it is refused, so a runaway or hostile
  server cannot fill the phone. At the other end, a download that ends more than 1 % (and at
  least 64 KiB) short of the published size has not finished: it fails, keeps its partial file,
  and resumes next time.
* **A resume asks for the rest of the same version of the file.** The response that began the
  partial file leaves its validator — a strong `ETag`, else `Last-Modified` — in a small file
  beside it, and a resume sends it back as `If-Range`. If the archive was republished in between,
  the server sends the whole new file and the old partial is discarded, instead of the new
  file's tail being joined to the old file's head. A validator the HTTP client could not send
  back (anything but printable ASCII, or longer than 512 characters) is not saved, and the resume
  goes out without one. A server that answers a resume with "nothing more" (HTTP 416) normally
  says how long its file is; if the partial file is exactly that long, the download had finished
  before the app was stopped, and the file is checked and installed. If the 416 states no length,
  the partial file is accepted only when it is not short of the published size. Any other
  partial file — longer or shorter than the server's file, so the start of some other version —
  is discarded and the download starts again, once.
* **The storage budget is checked first**, using the same reserve the recorder respects. A map
  download can never eat the recording headroom.
* Progress reporting is throttled to whole percents and a minimum interval, so a 250 MB download
  does not spend its time emitting state.
* **A wrong-schema archive is rejected here, not discovered on a drive.** `PmtilesArchive` reads
  the container header and the embedded `vector_layers` list and requires every source-layer the
  style draws (`MapStyleProvider.REQUIRED_SOURCE_LAYERS`) to be present. Without that check a
  valid archive in another schema would install cleanly and render a blank map — the one failure
  mode that looks like an app bug and stays invisible until someone drives somewhere. The failure
  detail names the missing layers.

### Failure reasons are distinguished

Because "it didn't work" is not actionable:

| Reason | Message |
| --- | --- |
| `NoNetwork` | Map installation needs an internet connection the first time |
| `NotPublished` | That region's map file is not available at the moment |
| `InsufficientStorage` | There is not enough free space to install the map |
| `DownloadFailed` | The map download could not be completed |
| `VerificationFailed` | The downloaded map data was incomplete or corrupt |
| `NotConfigured` | No offline map package is configured for this build |
| `Cancelled` | Map installation was cancelled |

`NotPublished` exists separately from `DownloadFailed` because retrying the *same* region will not
help — but choosing a different one may.

### Corruption recovery

A failed checksum deletes the partial and starts again, as does a download past the size
ceiling. A failed structural verify does the same. A download that merely stopped short keeps
its partial file for the next attempt. An installed archive that the renderer cannot read is
re-installable from the Storage screen, which deletes the directory and marker and repeats the
flow. Retrying a failed download from the driving screen needs the device unlock when the phone
is locked.

### Reading an archive is bounded

The archive is downloaded data, so the parsers that read it on the phone treat it as untrusted.
A vector-tile length check cannot overflow; gzip inflation is bounded (64 MiB per block, 16 MiB
for the metadata); packed-varint fields are limited to 65,536 values; and
PMTiles directory entry counts are bounded. A hostile or corrupt block is refused rather than
allowed to make the parser allocate without limit.

### Recording never waits for the map

`MapRepository` runs on the application scope. If the first run happens with no connection, the
app says so plainly and **carries on recording** — the recorder has no dependency on the map at
all. The install retries later.

## 4. Thermal subordination

`MapWorkBudget` is set by the thermal engine, and the ladder is: `Full` → `Reduced` (position
updates throttled) → `Frozen` (last frame kept, nothing new drawn) → `Disabled` (the `MapView`
is torn down and replaced with a placeholder). Plus `MapView.setMaximumFps()` under pressure.

The map is always subordinate to recording, and there is no code path by which the map can stop
or degrade the recorder.

## 5. Where the archives come from

The app downloads PMTiles archives published as release assets of
`github.com/tunlezah/DashCam`, tag `map-data-v1`. Eight packages are offered:

| Package | Size | Max zoom | Detail |
| --- | --- | --- | --- |
| All of Australia *(default)* | 231 MiB | 12 | highways and main roads, not every suburban street |
| New South Wales and ACT | 348 MiB | 14 | street level |
| Queensland | 250 MiB | 14 | street level |
| Victoria | 228 MiB | 14 | street level |
| Western Australia | 176 MiB | 14 | street level |
| South Australia | 94 MiB | 14 | street level |
| Tasmania | 55 MiB | 14 | street level |
| Northern Territory | 45 MiB | 14 | street level |

Every size in that table is the HTTP `content-length` of the actual asset, and every zoom range was
read from the archive's own PMTiles v3 header — not from a build log.

### Why whole-of-Australia is the default

Because it means a user who makes no decision at all still gets a working map, and because a driver
crossing a state border does not watch it blank out. The cost is honest and stated on screen: zoom
12 shows the road network but not every suburban street, so anyone who mostly drives in one state is
better off picking that state. The picker appears during first-run setup and again on the Storage
screen, and each row says both the size and whether it carries street-level detail.

### Several regions at once

Regions accumulate. Installing New South Wales and ACT alongside All of Australia keeps both, and
nothing removes a map except **Remove** on the Storage screen, which names the region it removes.
Every package lives in a directory of its own under `maps/`, so installing one never touches
another's files, and the Storage screen lists what each installed region costs.

Which map is shown is decided by `MapChooser` from each archive's *own* PMTiles header, not from
the catalogue: the most detailed installed map whose stated coverage contains the vehicle's
position. A state extract states a bounding box, and boxes overlap a little at the borders, so when
two equally detailed maps both cover the point the one it lies deepest inside wins — which is the
state the vehicle is actually in. With no position yet, the whole-country map is used, or whatever
was already showing.

Switching maps rebuilds the map view and empties its tile cache, so it must not happen on every fix
near a border. A map that is showing is kept for as long as it covers the vehicle; a more detailed
one takes over only once the vehicle is about 5 km inside it; leaving a map's coverage switches
away at once, because a map with no data under the vehicle is worse than a coarse one. Trip place
names come from the same rule without the hysteresis: the most detailed installed archive covering
the point. `MapChooserTest` pins every case, and Diagnostics → Offline map lists the installed
regions and the one in use.

### Why not self-host

Roadguard originally built its own whole-of-Australia archive, because no source appeared to exist
that could be downloaded per-install without freeloading on someone else's donation-funded server.
That reasoning still holds for third-party tile servers — Protomaps discourages hotlinking outright,
and Mapsforge's server is labelled "not suitable for mass downloads" — but it does not apply to
assets published by the same owner as this app, which is what these are.

The self-hosting path is therefore no longer on the critical path, and
`.github/workflows/build-offline-map.yml` is **not currently usable**: it builds Shortbread 1.0
tiles, and the styles now target Protomaps Basemap. Its own schema-compatibility gate will fail if
it is run, which is the correct outcome — it stops the workflow publishing an archive the app would
reject at install time. Making it useful again means pointing it at a Protomaps-basemap build, or
regenerating the styles for Shortbread. The file carries the same warning at the top.

The workflow is split into **two jobs** so its write token never sits beside downloaded code.
`build` holds a read-only token; it runs the downloaded tools — planetiler and the go-pmtiles
CLI, both still fetched at whatever version is current when the job runs (pinning them is the
owner's to do) — and hands the archive over as an artifact. `publish` holds the write token on a
fresh runner, runs no downloaded code, measures the archive's size and SHA-256 itself, and
validates everything it reads from the artifact. The `tag` and `area` inputs are validated, and
reach scripts only through the environment. Its actions are pinned to commit SHAs. **The workflow
has not been run since this change.**

For the record, the archive that path produced and verified earlier was 1,133,229,927 bytes,
sha256 `e5f65fad26e753c62ea13fda37b4ae90e5b79af52e1c841e30deb80194b0dfd8`, PMTiles v3, mvt, z0–14,
clustered, `pmtiles verify` clean.

### Why no checksum is pinned

The catalogue ships `sha256: ""` for every package, deliberately — the owner's decision, stated in
the catalogue's own `_comment`: "the assets can be republished by their own workflow, and a stale
pinned hash would make Roadguard reject a perfectly good archive." So a pinned hash would
eventually make Roadguard reject a perfectly good map — a self-inflicted outage with no upside.
The downloader still checks a SHA-256 whenever a catalogue entry pins one; the shipped catalogue
pins none. What bounds the download instead is the size ceiling in §3.

Verification is structural instead, and it is *stronger* for the failure that actually matters. See
§3: a checksum answers "are these the bytes I expected"; it cannot answer "will the style draw
anything from this file". A complete, valid archive in the wrong schema renders a blank map with
every layer silently matching nothing, and that is the case `PmtilesArchive` rejects at install
time — naming the missing layers in the failure detail.

## 6. Attribution and licensing

| Component | Licence |
| --- | --- |
| Map data | © OpenStreetMap contributors, **ODbL 1.0** |
| Protomaps Basemap schema | BSD-3-Clause |
| Noto Sans glyphs | SIL Open Font License 1.1 |
| Sprite set | as recorded in `app/src/main/assets/map/LICENCES.txt` |
| MapLibre Native | BSD-2-Clause |

Attribution is displayed on the map and repeated on the About screen. ODbL attribution is a
licence condition, not a courtesy.

## 7. What has been verified

| Claim | Status |
| --- | --- |
| `libmaplibre.so` contains a PMTiles source and accepts `pmtiles://file://…` | **Verified** by `strings` on the shipped native library |
| All eight published assets exist and are downloadable | **Verified** — HTTP 200 with a `content-length` for each; the sizes in §5 are those values |
| All eight are PMTiles v3, `mvt`, clustered, with the zoom ranges in §5 | **Verified** by parsing each archive's header over HTTP range requests |
| Every `source-layer` the styles draw exists in **every** one of the eight archives | **Verified** — checked against all eight; this is the check that would otherwise be a blank map |
| The `kind` values the style filters on are really present | **Verified** by decoding MVT tiles from the archives (Sydney z14, Wagga z13, Dubbo z12, Albury z6) and counting features per value |
| Styles are valid JSON with 18 layers, asset-relative glyphs and sprites, and the source-layer set the installer enforces | **Verified** — `MapAssetTest`, 12 JVM tests, reading the shipped assets |
| A wrong-schema, raster, truncated, or too-coarse archive is rejected with a stated reason | **Verified** — `PmtilesArchiveTest`, 21 JVM tests |
| The style renders acceptably on a Mali-G57 MP1 | **No recorded measurement.** The 18-layer budget is reasoning about draw calls, not a measured frame rate |
| The size ceiling, the short-download resume and the bounded parsers | **Verified** — unit tested (`MapDownloaderTest`, `PmtilesReaderTest`, `VectorTileDecoderTest`, `PmtilesArchiveTest`) |
| Install/resume/cancel/corruption paths behave as described on a phone | **Implemented and reviewed; the verification step and the downloader are unit tested, the rest is not.** The install path end to end needs a real filesystem and network — an instrumentation test, see `docs/testing.md` |
| The map renders on a phone after a real download | **No recorded test result.** The archives, the schema match and the style are all verified independently; no test of the map rendering on a phone after a real download has been written down |
