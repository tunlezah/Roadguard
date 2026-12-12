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
> The application is fully implemented, 919 automated tests pass, Android Lint is clean and both
> APKs build and verify. The owner has installed it on real phones and driven with it, many
> times. What does not exist is a written record of it: there are no
> screenshots in this repository, no recorded benchmarks and no recorded thermal validation, and
> this README does not pretend otherwise. [What is and is not
> verified](#what-is-and-is-not-verified) is the honest summary; `docs/testing.md` §5 is the
> detailed one.

## Features

### Recording
- **Segmented loop recording** — 1, 3 (default), 5 or 10-minute segments, oldest-first deletion.
- **Automatic quality** from a runtime capability probe. Not a device database, not a model
  whitelist — probed facts. Auto chooses the highest quality the device can *sustain for hours*,
  which is 720p30 on a low-end phone and 1080p30 on everything else. 4K is available manually,
  with a warning.
- **Normal camera orientation.** Portrait phone → portrait video; landscape phone → landscape
  video. Exactly like the stock camera app, with no invented angle system.
- **Burned-in overlays** — date/time and speed on by default; coordinates and weather available.
- **Microphone off by default**, and the permission is not requested until you turn it on.
- **Recording continues with the screen off**, via a camera foreground service and a partial wake
  lock held until the last clip has been closed.
- **Recording does not give up.** If another app takes the camera, the encoder fails, frames stop
  arriving or the memory card goes missing, Roadguard shows *Reconnecting* and keeps retrying —
  quickly at first, then once a minute — for as long as the session lasts, and resumes the moment
  the camera is back. Only Stop, your power settings, a nearly flat battery or a long stay parked
  end a recording. A configuration the camera refuses falls back to 720p30 or 480p30 instead of
  failing.
- **The last clip is looked after.** Switching the phone off closes the current clip first, and if
  Android kills the app mid-drive, a notification offers to resume recording with one tap.
- **Battery-safe mode** when Battery Saver is on, at a low-battery threshold, or on unplugging if
  you choose: the screen may sleep, the map stops animating, and recording drops to 720p30 without
  stabilisation. Never while charging, and never in the middle of a clip.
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
- **Recording is never stopped for heat.** The display, map, preview, stabilisation and second
  camera are given up first; recording quality is the last thing to go and recording itself never
  goes.
- Escalation is immediate, de-escalation takes 90 seconds and one step at a time, and every
  recording change lands **at a segment boundary** so nothing is ever truncated.

### Storage safety
- A reserve of `max(1 GiB, 4% of the volume)` that the loop can never spend.
- Default 5 GB loop, configurable, and reported honestly when the device has less room than you
  asked for.
- The two newest segments are never deleted, whatever the arithmetic says.
- Protected footage is never auto-deleted, and video files are **never moved or renamed** — so
  there is no window in which a half-finished move loses the footage an event was protecting.
- Start-up reconciliation repairs ten defined filesystem/index divergences, always biased toward
  keeping footage: unverifiable files are quarantined, never deleted, and an empty or unreadable
  recordings folder never empties the index.
- Each finished clip is flushed to the storage before it is marked complete, so a flat battery
  moments later cannot leave an unplayable "complete" clip.

### Offline maps
- MapLibre rendering a bundled style from a local PMTiles archive. Glyphs and sprites ship inside
  the APK, so **nothing at runtime contacts a tile or font server**.
- The whole-of-Australia archive downloads and installs itself on first run, with progress, pause,
  resume, checksum verification and corruption recovery. You are never asked to find a map file.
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

## Privacy

Two network requests exist in the entire application:

1. the **offline map download**, once; and
2. **weather**, only if you enable it (off by default), sending your position **rounded to about
   1.1 km** and nothing else.

Never sent, under any setting: video, audio, GPS, tracks, telemetry, diagnostics or identifiers.
There is no upload code to disable, no account system, no analytics SDK — and **CI fails the build
if a dependency matching a list of known telemetry SDKs ever appears** on the release classpath.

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
./gradlew :app:testDebugUnitTest   # 919 tests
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
| [`docs/storage.md`](docs/storage.md) | The reserve, the budget, what is never deleted, start-up repair |
| [`docs/event-detection.md`](docs/event-detection.md) | Every detector stage, the tuning table, and an honest statement of limits |
| [`docs/offline-maps.md`](docs/offline-maps.md) | PMTiles, the Protomaps Basemap schema, the 18-layer style, installation and recovery |
| [`docs/trips-and-tracks.md`](docs/trips-and-tracks.md) | Trips, the gap rule, place names from the offline map, GPX tracks and opening them in a map app |
| [`docs/privacy.md`](docs/privacy.md) | Everything that leaves the device, every permission, how to verify it |
| [`docs/testing.md`](docs/testing.md) | What runs, what it covers, **what is untested**, and a manual test plan |
| [`docs/benchmarking.md`](docs/benchmarking.md) | Calculated figures marked as calculated, and the measurements nobody has taken |
| [`docs/build.md`](docs/build.md) | Toolchain, signing, CI, reproducibility, the lint baseline |
| [`docs/troubleshooting.md`](docs/troubleshooting.md) | Symptom-first, starting with "recording stops when the screen turns off" |
| [`docs/research/`](docs/research/) | The full working research notes — 6,500+ lines, with the evidence trail |
| [`docs/screenshots/`](docs/screenshots/) | Why there are none, and how to capture them |

## What is and is not verified

**Verified, and reproducible from this repository:**

| | |
| --- | --- |
| Automated tests | **919 pass, 0 fail** — including 112 Compose UI tests that run on the JVM |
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
