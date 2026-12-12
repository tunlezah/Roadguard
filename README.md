<div align="center">
  <img src="icon.png" alt="Roadguard" width="120" />
  <h1>Roadguard</h1>
  <p><strong>An offline-first Android dashcam.</strong><br/>
  Records reliably, manages its own heat, never fills your phone, and never sends anything anywhere.</p>
</div>

---

## What it is

A dashcam application for Android 14 and later, built for continuous, unattended recording in a
windscreen cradle. It records in segments, protects footage around detected impacts, shows a
moving map that works with **no SIM and no data connection**, and manages the phone's temperature
so that recording survives a long drive in the sun.

It has no accounts, no cloud, no analytics and no telemetry. Everything stays on the device.

| | |
| --- | --- |
| **Minimum** | Android 14 (API 34) |
| **Target** | Android 16 (API 36), compiled against API 37 |
| **Baseline device** | Motorola Moto G04 — the app is designed to run well on it, not merely to install |
| **Also targeted** | Motorola Edge 60 Fusion |
| **Offline map** | Whole of Australia, installed automatically on first run |
| **Licence** | See [Licensing](#licensing) |

> ### Status: complete, building, and in use on real phones
>
> The application is fully implemented, 1,297 automated tests pass, Android Lint is clean and both
> APKs build and verify. The owner has installed it on real phones and driven with it, many
> times. What does not exist is a written record of it: there are no
> screenshots in this repository, no recorded benchmarks and no recorded thermal validation, and
> this README does not pretend otherwise. [What is and is not
> verified](#what-is-and-is-not-verified) is the honest summary; `docs/testing.md` §5 is the
> detailed one.

## Features

### Recording
- **Segmented loop recording** — 1, 3 (default), 5 or 10-minute segments, oldest-first deletion.
  The next clip's file is prepared before the current one is stopped, so the changeover costs as
  little as the camera allows. The gap is not zero, and no measurement of it has been recorded.
- **Automatic quality** from a runtime capability probe. Not a device database, not a model
  whitelist — probed facts. Auto records 1080p30 wherever the camera offers it and a hardware
  encoder confirms it, and 720p30 otherwise. 4K is available manually, with a warning.
- **Plates first, then hours.** A separate *Recording detail* setting decides how many bits each
  second of video gets: *Longest recording*, *Balanced* (the default) or *Highest detail* (the
  phone's own encoder setting). The default — 1080p at about 8 Mbps — is the balance between
  reading a number plate and keeping as much driving as possible. Resolution is what makes a plate
  readable at a following distance: taking a phone's main camera as about 65° across, a plate 10 m
  ahead is about 56 pixels wide at 1080p and about 37 at 720p, and around 40 is the least a person
  can read. And 8 Mbps is 3.6 GB an hour, so the default 5 GB loop holds about 83 minutes, against
  33–39 at a typical phone default of 17–20 Mbps. All of that is arithmetic, not a recorded
  measurement. An existing install that left quality on Auto follows the new default; one where a
  quality was chosen by hand keeps recording exactly as it did (*Highest detail*).
- **Normal camera orientation.** Portrait phone → portrait video; landscape phone → landscape
  video. Exactly like the stock camera app, with no invented angle system.
- **Burned-in overlays** — date/time and speed on by default; coordinates and weather available.
- **Microphone off by default**, and the permission is not requested until you turn it on.
  Switching it on or off needs the phone unlocked.
- **Recording continues with the screen off**, via a camera foreground service and a partial wake
  lock held until the last clip has been closed.
- **Recording does not give up.** If another app takes the camera, the encoder fails, frames stop
  arriving or the memory card goes missing, Roadguard shows *Reconnecting* and keeps retrying —
  quickly at first, then once a minute — for as long as the session lasts, and resumes the moment
  the camera is back. A recording that has stopped producing frames is noticed within about ten
  seconds, and each of the watchers that drive the recorder restarts by itself if it fails. Only
  Stop, your power settings, a nearly flat battery or a long stay parked end a recording. A
  configuration the camera refuses falls back to 720p30 or 480p30 instead of failing.
- **The last clip is looked after.** Switching the phone off closes the current clip first. If the
  app itself crashes, it closes the clip on the way out where the crash leaves it the time. If
  Android kills the app mid-drive, a notification offers to resume recording with one tap. And a
  clip that was cut off anyway — a kill, a flat battery — is rebuilt at the next start when that
  can be done safely (see [Storage safety](#storage-safety)).
- **An impact is on the disk within seconds.** A clip only becomes playable once it has been
  closed. So after an impact, or a tap on Protect, the clip being recorded is closed ten seconds
  later and a new one begun: the moment is then in a finished file, not in one a dying phone could
  leave unreadable.
- **Battery-safe mode** when Battery Saver is on, at a low-battery threshold, on unplugging if
  you choose, or on a charger too weak to keep up (charging, but with the level falling and at or
  below the threshold): the screen may sleep, the map stops animating, recording drops to 720p30
  without stabilisation, and clips are kept to one minute so that little is lost if the phone
  dies. Battery Saver aside, never while a charger is holding the level or raising it; and the
  clip being recorded is closed cleanly, never cut.
- **Starts by itself.** With *Start recording automatically* on (the default), recording begins
  each time you come back to Roadguard: when you open it, when you return to it from another app,
  and when you unlock the phone with Roadguard showing. On a phone left in its cradle on power,
  waking the screen is enough. Connecting vehicle power starts it too — or, if you chose *Ask me*,
  posts a notification to tap. Android does not let a camera start from behind another app or with
  the screen off, so power that arrives then posts "Power connected - tap to start recording", and
  recording starts as soon as Roadguard is on screen. Stop is respected: after you press it,
  nothing starts by itself until you record by hand. On battery, a screen that merely lights up
  over the lock screen does not restart a recording that your power or parking settings ended;
  unlocking does, and so does Record, which needs no unlock.
- **The screen gets out of the way.** While recording, after 30 seconds without a touch the screen
  dims right down (the default on a new install) or, if you choose, goes black apart from a small
  recording line. A touch brings it back, and the touch that wakes a black screen presses nothing
  else. An existing install keeps its screen bright until you change the setting. Heat dims the
  screen whatever the setting says.
- **Pauses when parked.** Once the motion sensor shows the car has not moved for ten minutes — and
  GPS, when it has a fix, agrees: no speed, and no position change beyond what drift explains —
  the clip is closed, the camera and GPS are released and the screen may sleep. Recording resumes
  by itself, with no countdown, the moment the car moves off with the phone still in its mount, or
  when power is connected. After a further 30 minutes without moving Roadguard switches off completely and
  says so in a silent notification that records again with one tap. Both times are adjustable, and
  the whole thing can be turned off. See [`docs/architecture.md`](docs/architecture.md) §3.4.

### Location reminders
- **A gentle reminder to switch Roadguard off** at the places you choose — home, work, the shops.
  Mark each one on the offline map by moving it under a fixed marker, name it, and pick a radius
  (25–300 m, or custom). No address is typed and nothing is looked up.
- **Only when parked there.** The chime plays once Roadguard has paused recording because the car
  is parked *and* GPS puts the parked car inside an enabled place — never while driving through
  one. It reuses the parking detector's verdict and the fixes it already has; GPS is not switched
  back on for it.
- **Soft, short and repeating**: three electronic dings like a seatbelt reminder, every minute by
  default, until the car moves, you silence it (on screen or from the notification), or Roadguard
  switches itself off. Places can be switched off, edited and deleted, and all of them are drawn on
  a map with their circles. See [`docs/architecture.md`](docs/architecture.md) §3.5.

### Event protection
- **Multi-stage impact detection**, not a threshold: rolling history, energy and duration
  features, rejection of vertical-dominated road inputs, rejection of the phone being handled,
  GNSS speed context, then a weighted confidence score.
- **30 s before / 60 s after** an event is protected by default, and protection claims *both*
  segments when an event lands on a boundary.
- **Manual Protect** — one tap, and it outranks every classifier.
- **Near-misses are reported**, with the reason each candidate was rejected, so the sensitivity
  setting is something you can reason about rather than guess at.
- **A brake indicator** — a tiny red LED burned into the corner of the video while GNSS shows
  the vehicle braking, with a soft halo for hard braking. Purely an annotation: it never
  protects footage and never writes anything. See [`docs/event-detection.md`](docs/event-detection.md) §11.

### Trips and tracks
- **Recordings are grouped into trips** — one per drive, split where the recording times jump by
  more than two minutes — and each trip is **named from the offline map**: suburbs by default
  ("Harrison → Braddon"), cities when the drive moves between two ("Canberra → Sydney"). The names
  come from the map archive already on the phone; nothing is looked up online.
- **A GPX track of every trip**, on by default, written crash-safely as you drive. Open it in
  CoMaps or Organic Maps, or share it, from the recordings list. It stays on the device and is
  deleted with the trip's last clip. See [`docs/trips-and-tracks.md`](docs/trips-and-tracks.md).

### Thermal management
- A dedicated four-level policy engine: `Normal` → `Elevated` → `High` → `Critical`.
- **Recording is never stopped for heat.** First the screen is dimmed, the map is redrawn less
  often, and stabilisation and the second camera are given up. At `High` the map is paused, the
  burned-in overlay goes, the frame rate drops to 24 and the bitrate by 15 % — with the
  resolution, the thing that makes a plate readable, kept. Only at `Critical` is the resolution
  reduced, and clips are then kept to one minute so that a thermal shutdown loses little.
  Recording itself never goes.
- Escalation is immediate, de-escalation takes 90 seconds and one step at a time, and every
  recording change lands **at a segment boundary** so nothing is ever truncated.
- When heat has changed something you would notice, a banner on the driving screen says what, and
  why.

### Storage safety
- A reserve of `max(1 GiB, 4% of the volume)` that the loop can never spend.
- Default 5 GB loop, configurable, and reported honestly when the device has less room than you
  asked for.
- The loop deletes the oldest clip first, in the order the clips were recorded rather than by
  their clock time, so a change to the phone's clock cannot reorder what is deleted. The two
  newest segments are never deleted, whatever the arithmetic says.
- Protected footage is never deleted automatically, and a clip is **never moved to protect it** —
  so there is no window in which a half-finished move loses the footage an event was protecting.
- Start-up reconciliation repairs the defined ways the files and the index can come to disagree,
  always biased toward keeping footage: a file that cannot be read is moved to a quarantine folder
  rather than deleted, and an empty or unreadable recordings folder never empties the index.
- **A clip that lost its ending is rebuilt.** A clip cut off by a kill, a crash or a flat battery
  has no index and will not play. At the next start it is moved to quarantine, as before; then,
  once the index is repaired and recording is free to begin, Roadguard tries to rebuild a playable
  copy from the video that did reach the disk. Until that is done the clip is listed as missing.
  The copy then takes the clip's place in the list, with its trip and its protection, and the
  player says that it was recovered; the original stays untouched in quarantine. Timing in a
  rebuilt clip is approximate. Roadguard refuses whenever it is not sure — a clip
  recorded with sound, one it cannot find a decoder configuration for, one under a second long,
  or when there is not room for the copy plus 1 GiB — and that clip simply stays in quarantine.
- **Quarantine does not grow for ever.** An unreadable file is kept for 14 days, and is given up
  sooner only when deleting unprotected clips cannot free enough room to keep recording. A
  quarantined clip that was protected, and has no rebuilt copy, is kept until you delete it
  yourself (*Storage → Delete unreadable files*, which asks for the phone's unlock).
- Each finished clip is flushed to the storage before it is marked complete, so a flat battery
  moments later cannot leave an unplayable "complete" clip.

### Offline maps
- MapLibre rendering a bundled style from a local PMTiles archive. Glyphs and sprites ship inside
  the APK, so **nothing at runtime contacts a tile or font server**.
- The whole-of-Australia archive downloads and installs itself on first run, with progress, pause,
  resume and corruption recovery. A download that runs well past the published size is refused,
  and one that stops short is resumed rather than restarted. The archive is checked against a
  SHA-256 when the catalogue pins one; the shipped catalogue pins none, because the archive is
  republished by its own workflow and a stale hash would reject a good map (see
  [`docs/offline-maps.md`](docs/offline-maps.md)). You are never asked to find a map file.
- Add a state at street level and keep the whole-country map too. The map shows the most detailed
  region that covers where you are, and the rest of the country everywhere else.
- After that: no SIM, no mobile data, no Wi-Fi, and the map still works.

### Interface
- Video and map at roughly 50/50 — stacked in portrait, side by side in landscape, chosen from the
  **actual window size** rather than a hard-coded aspect ratio.
- **Preview zoom is display-only** and provably cannot reach the encoder. The screen says so, in
  words, while you use it.
- Four themes: Light, Dark, System and OLED-black.
- Stock Material icons throughout, fetched verbatim from Google's repository — nothing invented.
- Diagnostics that show *why* Auto chose what it chose, with every value tagged
  `[measured]`, `[inferred]`, `[simulated]` or `[not reported]`.

### On a locked phone
- Roadguard shows over the lock screen, because a dashcam has to be usable without unlocking the
  phone at every set of lights. **With the phone locked you can start and stop recording, protect
  a clip, and watch recordings.**
- **Anything that deletes, shares or changes a setting asks for the phone's own unlock first**:
  deleting anything, removing protection, sharing a clip or a track, switching the microphone,
  retrying the map download, and every settings, storage, diagnostics and reminder-place screen.
  If the phone locks while one of those screens is open, Roadguard goes back to the driving
  screen. What only changes what is on the screen — showing or hiding the map, the preview zoom,
  re-centring the map, silencing a reminder chime, the About page — stays open.
- A notification never shows the name of a reminder place, and the driving screen hides it while
  the phone is locked.
- This is a deliberate trade, and it has a cost: anyone holding the locked phone can watch what it
  recorded. They cannot delete it, share it or change how Roadguard behaves.

## Privacy

Two network requests exist in the entire application:

1. the **offline map download**, once; and
2. **weather**, only if you enable it (off by default), sending your position **rounded to about
   1.1 km** and no identifier of you or the phone.

Never sent, under any setting: video, audio, GPS, tracks, telemetry, diagnostics or identifiers.
There is no upload code to disable, no account system, no analytics SDK — and **CI fails the build
if a dependency matching a list of known telemetry SDKs ever appears** on the release classpath.

Recordings are ordinary video files in the app's own storage. Roadguard does not encrypt them
itself — the phone's storage encryption is what protects them — and a clip you share carries
whatever was burned into it.

Full detail, including the complete permission list and how to verify all of this yourself, in
[`docs/privacy.md`](docs/privacy.md).

## Building

```bash
git clone https://github.com/tunlezah/Roadguard.git
cd Roadguard
./gradlew :app:assembleDebug
```

Needs JDK 21 and the Android SDK (platform 37, build tools 37.0.0). Gradle comes from the wrapper,
pinned by version **and SHA-256**.

```bash
./gradlew :app:testDebugUnitTest   # 1,297 tests
./gradlew :app:lintDebug
./gradlew :app:assembleRelease
```

Release signing is optional and no key is committed; without one, `assembleRelease` falls back to
the Android debug key and stamps the version `-unsigned-release` so CI can publish something you
can actually sideload. See [`docs/build.md`](docs/build.md).

## Documentation

| Document | What is in it |
| --- | --- |
| [`docs/architecture.md`](docs/architecture.md) | Layers, who owns the camera, the segment loop, why there is no DI framework and no codec setting |
| [`docs/research.md`](docs/research.md) | The findings that changed the design, and how each was established |
| [`docs/feature-research.md`](docs/feature-research.md) | Every default and where it came from; what is deliberately not implemented, and why |
| [`docs/thermal-management.md`](docs/thermal-management.md) | Signals, levels, the full mitigation ladder, the test harness |
| [`docs/device-profiles.md`](docs/device-profiles.md) | How a device tier is *earned* from probed facts, and what each tier gates |
| [`docs/storage.md`](docs/storage.md) | The reserve, the budget, what is never deleted, start-up repair, quarantine and rebuilding cut-off clips |
| [`docs/event-detection.md`](docs/event-detection.md) | Every detector stage, the tuning table, and an honest statement of limits |
| [`docs/offline-maps.md`](docs/offline-maps.md) | PMTiles, the Protomaps Basemap schema, the 18-layer style, installation and recovery |
| [`docs/trips-and-tracks.md`](docs/trips-and-tracks.md) | Trips, the gap rule, place names from the offline map, GPX tracks and opening them in a map app |
| [`docs/privacy.md`](docs/privacy.md) | Everything that leaves the device, every permission, how to verify it |
| [`docs/testing.md`](docs/testing.md) | What runs, what it covers, **what is untested**, and a manual test plan |
| [`docs/benchmarking.md`](docs/benchmarking.md) | Calculated figures marked as calculated, and the measurements that have not been recorded |
| [`docs/build.md`](docs/build.md) | Toolchain, signing, CI, reproducibility, the lint baseline |
| [`docs/troubleshooting.md`](docs/troubleshooting.md) | Symptom-first, starting with "recording stops when the screen turns off" |
| [`docs/research/`](docs/research/) | The full working research notes — 6,500+ lines, with the evidence trail |
| [`docs/screenshots/`](docs/screenshots/) | Why there are none, and how to capture them |

## What is and is not verified

**Verified, and reproducible from this repository:**

| | |
| --- | --- |
| Automated tests | **1,297 pass, 0 fail** — including 164 Compose UI tests that run on the JVM |
| Android Lint | clean, against a baseline of four reviewed categories |
| Debug APK | builds, `apksigner verify` passes |
| Release APK | builds (minified, resource-shrunk), `apksigner verify` passes |
| APK contents | `minSdk` 34, `targetSdk` 36, label "Roadguard", ABIs arm64-v8a/armeabi-v7a/x86_64 |
| Offline map archives | all eight published packages verified: PMTiles v3, `mvt`, clustered, and every source-layer the style draws present in each |
| No telemetry dependencies | asserted by CI on every push |

**Exercised in real use, but with no recorded measurement:**

The app has been installed on real phones and driven with many times. No instrumented figure
from those drives has been written down, so none is claimed here:

- No recorded bitrate, storage rate, battery drain, frame rate or rollover gap. Every figure in
  `docs/benchmarking.md` is arithmetic or a build-machine measurement, and is labelled as such.
- No recorded test of plate legibility. The default quality rests on arithmetic from resolution
  and an assumed field of view, not on footage that was examined.
- Rebuilding a cut-off clip is covered by unit tests on a small sample clip, and was checked by
  hand on clips made and cut short on a build machine. **There is no recorded test against a clip
  that a phone cut off**, which is the case it exists for.
- The offline-map build workflow has not been run since it was split into a read-only build job
  and a publishing job.
- **No recorded thermal validation.** The thermal harness is explicitly simulated, and everything
  it produces is tagged `[simulated]` all the way to the exported report.
- No recorded drive traces, so the event-detection thresholds are reasoned starting points, not
  measurements.
- No instrumentation tests exist; the opt-in emulator CI job currently has nothing to run.
- The location reminder chime's timing, audio focus and routing on a real phone with the screen
  off have no recorded test result (`docs/testing.md` §5.7).
- **No screenshots** in this repository yet; a fabricated one would be a lie about the product.

The offline map now installs itself on first run from published archives, with no manual step. See
[`docs/offline-maps.md`](docs/offline-maps.md).

## Licensing

| Component | Licence |
| --- | --- |
| Map data | © OpenStreetMap contributors, **ODbL 1.0** |
| Weather data | Open-Meteo, **CC BY 4.0** |
| Material icons | Google, **Apache-2.0** |
| Noto Sans glyphs | **SIL OFL 1.1** |
| MapLibre Native | BSD-2-Clause |
| Application icon | supplied artwork, used as provided and not reinterpreted |

Attribution for the map and weather data is displayed in the app, on the map and on the About
screen, because it is a licence condition rather than a courtesy.

---

<div align="center">
<sub>Roadguard keeps your footage on your phone. That is the whole idea.</sub>
</div>
