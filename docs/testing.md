# Testing

> **The most important sentence in this document:** Roadguard has been installed on real phones
> and driven with many times, but no test log and no instrumented measurement from those drives
> has been written down. Everything below is either a test that genuinely executes on the JVM —
> and the counts and results are real — or a manual procedure whose result has not been recorded.
>
> Nothing has been claimed as tested that was not. §5 lists, explicitly, what is untested.

---

## 1. What runs, and what it found

```bash
./gradlew :app:testDebugUnitTest
```

**1,266 tests. 0 failures. 0 errors. 0 skipped.** About 50 seconds of test execution on a warm
build.

| Suite | Tests | What it holds in place |
| --- | --- | --- |
| `RecordingProfileSelectorTest` | 63 | The whole Auto decision table: 1080p on every tier only with a hardware encoder confirming it, thermal step-down (none at `High`), camera and encoder support, frame-rate caps, the *Recording detail* bitrate table with its frame-rate, HEVC and thermal scaling and the encoder's range, dual-camera and stabilisation gating, and the rationale strings; the battery-safe 720p30 ceiling; and the safe fallbacks a refused camera configuration drops to |
| `SettingsValidationTest` | 41 | Every numeric setting clamps; no persisted value can put the recorder in an impossible state; the removed GPS modes map onto today's two settings; parking never below five minutes, its watch never above an hour; the location reminder's interval between 15 s and 10 min |
| `StorageBudgetTest` | 44 | Reserve arithmetic at both bounds, trim trigger and target, `keepNewest`, protected exclusion, cleanup in insertion order, zero and pathological budgets; quarantine's two-week lifetime, its six-hourly check, the protection exemption and the all-or-nothing pressure trim |
| `ThermalPolicyTest` | 27 | Immediate escalation, the 90 s de-escalation hold, single-step descent, signal priority, battery fallback only when nothing better exists; `High` keeping the resolution, only `Critical` changing it, and `Critical`'s one-minute clips |
| `ProtectionPlannerTest` | 25 | Overlap-not-containment, boundary-straddling events claiming both segments, in-progress segments counting only to *now*, crash-interrupted recovery |
| `PlaceRankingTest` | 14 | Which suburb, town or city a coordinate is named after, against the places decoded from the real archives around Canberra: the 3/8/20 km radii, population settling Canberra over Queanbeyan, towns never standing in for cities, duplicate collapse |
| `StorageReconcilerTest` | 29 | **Robolectric**, real files and an in-memory Room database. An empty or unreadable recordings folder never empties the index; a missing chosen volume stops the pass; an interrupted clip is recovered or quarantined by what its file holds, and left alone when it is whole but unreadable; a finished clip with no index, or an index cut short, is quarantined and the one before it kept; a lost file is adopted, or left in place when whole but unreadable. Then the two phases: phase one copies nothing and keeps the waiting clips' rows; a quarantined clip holding real H.264 video is salvaged and keeps its row, one with sound is not; at most three per start; a process dying between the phases loses nothing; protection follows a clip that overlaps an interrupted event into quarantine; a clip protected while it is rebuilt stays protected, and one deleted meanwhile leaves no copy and no row |
| `Mp4SalvageTest` | 24 | Rebuilding a clip that lost its index, on clips made with `ffmpeg`: from a donor or from in-band parameter sets, a cut inside the index, a torn last unit, zero padding; and every refusal — sound, unknown codec, no configuration, a donor of another size, under a second, bytes that do not parse, B-frames, no space, a borrowed configuration that decodes no frame — leaving nothing behind and never overwriting, including a file that takes the name while the clip is being rebuilt |
| `StorageHygieneTest` | 24 | **Robolectric.** The loop deletes the first recorded clips even when the clock went backwards; new clip and track names never take one already on disk; quarantine ages out after two weeks counted from the move (with a marker where the restamp is refused), gives way only for what the loop could not free, and never takes the only copy of protected footage, including under a numbered name; emptying it by hand |
| `QuarantineNameTest` | 6 | Numbered quarantine names lead back to the clip they came from, and markers are told apart from footage |
| `StorageManagerWritingTest` | 3 | **Robolectric.** The clip being written is counted in the loop total and marked as being written until the recorder is done with it |
| `FreeSpaceActionTest` | 7 | What the Storage screen says a clean-up did, naming old clips and unreadable files from quarantine apart |
| `StorageSqueezeAlarmTest` | 10 | One alert when protected footage passes the warning size or leaves the loop under fifteen minutes, re-armed only once the squeeze has cleared |
| `Mp4InspectorTest` | 11 | **Robolectric.** Playable, whole-but-unread and truncated verdicts follow the file's bytes; an index box cut short at the end of the file does not count as an index; the box scan stops at a box that overruns |
| `MainChromeUiTest` | 30 | **Compose UI.** Start/stop mapping to recorder state — including Stop during the start-up countdown and while reconnecting, and Resume plus Stop while parked — protect enabled across a rollover and while reconnecting, every control's content description, status chips appearing and disappearing correctly |
| `PreviewFitTest` | 19 | Auto fill-to-panel, the 1.35× ceiling, road bias, crop and letterbox reporting, degenerate inputs |
| `ImpactDetectorTest` | 19 | Every detector stage: windowing, features, each discriminator, confidence arithmetic, cooldown |
| `BrakeDetectorTest` | 20 | The braking indicator: lit only by GNSS-confirmed deceleration, escalated but never lit by the accelerometer, released with hysteresis |
| `OverlayComposerTest` | 4 | The braking light in the burned-in overlay obeys the speed and GPS-storage settings |
| `DropCounterTest` | 4 | The sensor buffer holds several seconds of the fastest stream, and every dropped sample is counted |
| `SegmentPlannerTest` | 18 | Rollover reason priority, the 20-second minimum, queued reconfiguration |
| `SegmentTargetsTest` | 18 | How long a clip runs: the 60 s plan cap and its 20 s floor, applied to the running clip but never raising it; the early close ten seconds after an event and its one-minute cooldown; the stall thresholds (10 s after frames, 15 s before the first) and the two-second watchdog |
| `CrashFinalizerTest` | 9 | A crash closes the clip and is then passed on unchanged, whatever the finaliser does; a second crash during finalisation is not held up; the wait stays inside the few seconds Android allows |
| `SupervisedCollectorTest` | 7 | A failing collector restarts after a second, stops after five restarts in a sliding minute, and cancellation is never caught |
| `RecordingControllerStopTest` | 6 | A user-initiated stop settles on *Idle*, never parking in the transient *Stopping* state; a second stop is harmless; a Stop pressed straight after Start wins; a start with no recording service fails visibly; a shutdown with nothing recording changes nothing; the crash finaliser retires the session so a start already requested never runs |
| `PowerPolicyTest` | 30 | The low-battery stop, which charging only escapes while the level is not falling, and a nearly flat phone just plugged in that keeps recording; the power-connect and disconnect behaviours; when battery-safe mode applies, including on a charger that is losing ground; that it only ever tightens the thermal plan, keeps clips to a minute and leaves the overlay and bitrate alone; and the one-minute debounce against a flickering charger |
| `BatteryTrendTest` | 13 | When the battery level counts as falling: a drop starts it, it lasts until the level is 2 % above the lowest point, a saw-toothing charger does not flip battery-safe mode, and a change of charger, plug or a missing reading starts again |
| `PowerStartPrompterTest` | 9 | The "Power connected - tap to start recording" prompt: posted when power arrives in the background, always for *Ask me*, never for a phone that started up already on power, withdrawn when power goes |
| `RecoveryPolicyTest` | 18 | Recovery never gives up: the fast-then-slow retry schedule, forced rebinds, the five-minute wake-lock budget on battery and no limit on external power, the 30-second alert, and what each kind of failure asks for |
| `RecordingNotificationContentTest` | 17 | What the recording notification says and offers in every state, including *reconnecting*, *stopped* and *parked*, the quiet notice when a parked session switches off, that progress alone never re-posts it, and -- parked at a reminder place -- "Parked at a reminder place" and a *Silence reminder* action, never the place's name |
| `RecordingNotificationsAndroidTest` | 6 | **Robolectric.** The urgent channel is high importance and vibrates; interrupted and stopped go to it; the resume prompt carries a fresh one-time token; the notification keeps its controls on the lock screen and never names the place; the wake lock is re-applied often enough that its timeout cannot lapse |
| `BackgroundHealthTest` | 6 | The once-per-session warning when Android restricts the app in the background or its notifications are off, and the Diagnostics section behind it |
| `RecordingUiStateTest` | 8 | When the wake lock is held (until the last file is closed, and through the parked watch), when a session counts as active, and when Protect is offered |
| `StillnessTrackerTest` | 17 | When the vehicle is *verifiably* still: no motion data is never still, nor are the first seconds of a drive; a door or a gust does not restart the count, an engine left running does; GNSS speed and position veto only on consecutive fixes, inside an accuracy-scaled radius |
| `MovementWatchTest` | 14 | When a parked recording comes back: a cradled phone shaken like a moving car trips it in seconds; lying flat, walking, a turning hand, a door or sensor noise do not; GNSS at driving pace does, whatever the pose |
| `ParkingPolicyTest` | 8 | The three tiers: park only after the whole time and only from a running session, resume on movement or when switched off, sleep only once the watch is over, and movement beats sleep |
| `ParkingTraceTest` | 6 | Seeded synthetic traces through the whole pipeline, raw samples to decision: a parked phone's noise is ten minutes of stillness, a drive's vibration — even a smooth road's — never is, drive–park–wait–drive-off lands in each tier at the right moment, and walking off with the phone or leaving it on a seat never resumes |
| `MotionMeterTest` | 8 | One-second accelerometer windows: a constant bias reads as still, vibration spans all three axes, gravity is averaged as a direction and the zero placeholder is skipped |
| `GravitySmoothingTest` | 4 | The derived gravity filter keeps its half-second time constant at 100 Hz and at the parked watch's 25 Hz |
| `ForegroundServiceTypesTest` | 5 | The service claims location and microphone only with both the setting and the permission, so a declined permission can never stop recording |
| `MapWorkBudgetTest` | 5 | The thermal and battery-safe map budgets really reduce map work: no animation when reduced, off screen when frozen |
| `SessionJournalTest` | 10 | **Robolectric.** An interrupted session survives a process restart and produces exactly one resume prompt; a deliberate stop produces none; and an explicit Stop latch survives a restart, is independent of the interrupted-session flag, and clears on a manual start; a resume token works once and only for the journal that issued it |
| `RecordingLifecyclePolicyTest` | 15 | The service stands down only when armed, idle and holding no wake lock, and never while parked; coming back to the app and vehicle power auto-start only when set up, enabled and not standing down after an explicit Stop or an active session; which stops re-arm auto-start, and when a screen that wakes with Roadguard on top counts as a return (no lock screen, or external power that was already there; never over a locked lock screen on battery, and never because power arrived while the screen was off); a cold launch already on power is not a connection; a resume needs the flag and a one-time token |
| `ScreenSaverPolicyTest` | 16 | The screen saver: nothing for thirty seconds without a touch, nothing unless frames are being written or while a dialog has focus, heat raising keep-bright to a dim, the black screen detaching the preview, swallowing the waking touch and moving its line each minute |
| `RoadguardDestinationsTest` | 13 | Only the live screen, the recordings, the player and About open over the lock screen; a gated screen is entered only after an unlock, once; re-locking with a gated screen anywhere on the stack goes back to the live screen |
| `MainScreenGatedActionsTest` | 6 | While locked, switching the microphone and retrying the map download wait for the unlock |
| `SettingsComponentsUiTest` | 16 | **Compose UI.** Disabled rows still explaining themselves, the picker showing unsupported options greyed with a reason, sliders announcing values in words |
| `SensorTraceTest` | 16 | Synthetic pothole / speed-bump / handling / braking / impact traces classifying as intended |
| `DeviceTierScorerTest` | 16 | Every scoring combination, and both vetoes (`isLowRamDevice`, no hardware 1080p encoder) |
| `VideoOverlayChromeUiTest` | 16 | **Compose UI.** The display-only guarantee (§5) in both the caption and the accessibility description, and blocker messaging with and without an action |
| `ScreenSaverUiTest` | 5 | **Compose UI.** The black overlay's line, a tap that wakes it pressing nothing underneath, the thermal banner, and the *Recording detail* and *While recording, dim the screen* rows |
| `GalleryLockUiTest` | 24 | **Compose UI.** Over the lock screen, removing protection, sharing a clip or a track, opening a track and deleting a clip or a trip's clips each wait for an unlock and happen once, a cancelled unlock does nothing, and protecting and playing need none |
| `StorageLockUiTest` | 10 | **Compose UI.** Unprotecting, deleting, *Free space now*, a new loop budget and emptying quarantine wait for an unlock, and so do choosing where to record, choosing a map region, downloading a map and removing one; pausing a download does not |
| `SettingsRepositoryTest` | 12 | Round-tripping through DataStore, defaults, migration of absent keys |
| `SettingsMigrationTest` | 6 | Existing installs: quality on Auto moves to Balanced, a resolution chosen by hand to "Highest detail"; an install that finished setup keeps its screen bright, a fresh one dims |
| `SettingsWordingTest` | 2 | *Ask me* says it posts a notification; *Recording detail* states plate readability as an aim, not a result |
| `PreviewFitTransformTest` | 14 | The preview fit as the viewfinder applies it: absolute uniform scale, the Auto ceiling, centring in the non-overflowing axis, the road bias only where there *is* vertical overflow, and the landscape geometry that used to clip the top and band the bottom |
| `LocationRequestsTest` | 16 | Shared ownership of the GNSS receiver: shortest interval wins, releasing one client leaves the others running, and thermal throttling of the recorder cannot slow the map down |
| `OverlayLayoutTest` | 22 | The burned-in overlay never draws one label over another: every ladder resolution in both orientations, all 63 non-empty field combinations, two font metrics, hostile strings, and the arrangement/shrink fallbacks |
| `TripAssemblerTest` | 10 | The 2-minute gap rule that groups clips into trips and continues a trip after a relaunch, at the boundary, out of order, and with clocks that disagree |
| `TripRepositoryTest` | 2 | **Robolectric.** A prune that starts while a recording is opening its trip does not delete that trip; an empty trip nobody is recording is still pruned |
| `GalleryTripUiTest` | 13 | **Compose UI.** A trip card names the drive and its counts, hides its clips until asked, offers the track buttons only when a track exists, protects a whole trip from its menu, still shows clips no trip has claimed, says where to look when the list is empty, and marks a clip still being recorded as unopenable |
| `PlaybackProblemsTest` | 6 | What the player says when playback fails: missing, unreadable, damaged, undecodable, each in words a driver can act on |
| `RecoveredClipTextTest` | 2 | A rebuilt clip gets the player's "Recovered" note and a clean profile label; an ordinary clip gets neither |
| `GalleryViewModelTest` | 5 | **Robolectric.** Clips with and without a trip are always listed, and a growing track is redrawn at most once a minute |
| `PmtilesReaderTest` | 19 | PMTiles tile ids per the spec, tile coordinates, the header's stated coverage (and its absence), and reading tiles through root and leaf directories and run-length entries of a hand-built archive, then decoding its `places` layer; gzip bombs, over-long packed fields and over-large directories refused before they allocate |
| `VectorTileDecoderTest` | 5 | Length checks that cannot overflow or loop |
| `MapDownloaderTest` | 30 | The size ceiling (half again, at least 64 MiB, never overflowing), a server that lies about or announces too much, a stream that ends short keeping its partial file for a resume, a stale oversized partial discarded, and a pinned checksum still checked; resuming with `If-Range` against the saved validator, a republished file replacing the partial whole, a validator the client cannot send ignored; and HTTP 416 judged by the length it states — the finished download only when the partial file is exactly that long, otherwise fetched again once |
| `MapChooserTest` | 15 | Which of several installed maps is shown: the most detailed covering the vehicle, the deeper of two overlapping state boxes, no switch for a fix that merely brushes another map's edge, an immediate switch on leaving coverage, and the whole-country map with no position |
| `GpxWriterTest` | 17 | The track is a valid GPX document before any point and after each one, reopens for appending, is repaired when reopened after being cut off mid-write (back to its last whole point), renames both `<name>` elements atomically, and streams back thinned for the route thumbnail — counting each multi-line point once and staying in order across a long track |
| `TripNamingTest` | 9 | Suburbs by default, cities between cities, towns alone in the country, loops, unknown ends and the time-based fallback |
| `TrackPointFilterTest` | 8 | Five-metre movement, the 30 s stationary heartbeat that counts no distance, poor fixes ignored |
| `RouteSketchTest` | 4 | Track points fitted into the unit square with their real proportions |
| `RoadguardMigrationTest` | 4 | The 1→2 and 2→3 migrations validated against the exported schemas, keeping existing clips and trips, adding the trip columns and then the reminder-places table, and 1→3 in one go |
| `LocationReminderEngineTest` | 42 | When a location reminder plays: only parked **and** inside an enabled place -- never driving through one; fixes too vague, stale, cached or moving ignored; a sharp fix from before the car stopped not used; GNSS released after parking still reminding from the last reliable fix; the boundary inclusive; hysteresis against drift; overlapping places choosing the closest centre, then the lower id, and still one chime per interval; the interval, silencing, re-arming on the next park, and stopping at once when the car moves or a place is disabled, deleted or moved |
| `LocationReminderMonitorTest` | 18 | The reminder through the whole parking lifecycle on a virtual clock: recording, parking with GNSS released and nothing on screen, chimes on schedule, moving off, parking again, silencing, switching off, and the extended-parking shutdown ending the reminder and releasing the sound; an older service instance cannot stop a newer one's monitor |
| `ReminderLocationRepositoryTest` | 14 | **Robolectric**, a real Room database on a file. Creating, editing, deleting, enabling and disabling places; invalid radii, names and positions refused before they reach the disk; places and deletions surviving the database being closed and reopened; and after such a restart, the reminder playing at a place saved before it |
| `ReminderLocationValidationTest` | 11 | The radius presets and limits, names normalised and bounded, positions on the globe, every problem reported |
| `ParkedPositionEstimatorTest` | 11 | The parked position is the sharpest fix since the still period began; only a strictly sharper fix replaces it while parked; nothing carries over to the next stop; memory bounded; the GNSS thresholds are parking's own |
| `ReminderGeometryTest` | 9 | Distances, the inclusive boundary to the millimetre, destination points and drawn circles on the radius, the antimeridian |
| `ChimeSynthTest` | 7 | The chime as numbers: about two seconds, peaking 10 dB below full scale, starting and ending in silence, three distinct decaying dings at a moderate pitch, deterministic |
| `ChimePlayerTest` | 11 | One sequence at a time; each output and the audio focus released when a sequence ends, is stopped, or loses focus to a call; nothing played without focus; the sound synthesised only when first needed |
| `ReminderUiModelTest` | 17 | **Robolectric** (for `org.json`). The editor's draft, the words the screens use, well-formed GeoJSON for circles and labels -- including a name with quotes, backslashes and control characters -- and the map framing |
| `LocationRemindersUiTest` | 28 | **Compose UI.** The places list -- names, radii, on/off, edit -- delete asking first and cancelling cleanly, the empty state, the reminder settings and the reasons reminders cannot work, the live status with *Silence*, the editor's radius presets, custom radius and validation, and the driving screen's reminder banner |
| `ParkedReminderTextTest` | 2 | Locked, the driving screen's reminder banner uses the generic wording, not the place's name |
| `PmtilesArchiveTest` | 21 | PMTiles v3 header parsing, and rejection of wrong-schema, raster, truncated, unsupported-version and too-coarse archives — each with a stated reason |
| `MapAssetTest` | 12 | The shipped styles and map catalogue: the style/installer source-layer contract, asset-only glyphs and sprites, the layer budget, day/night structural parity, and every catalogue entry's size, zoom, URL and licence |
| `ThemeUiTest` | 11 | **Compose UI.** All four themes; OLED being true black in every surface role and still true black under dynamic colour |
| `RoadguardWindowInfoTest` | 7 | The pane-arrangement rule, including ties, one-dp differences, freeform and foldable windows |
| `RoadguardColorContrastTest` | 5 | Status colours meeting contrast against their own backgrounds, in every palette |
| `ActivePlanLineTest` | 2 | Diagnostics' line for the active plan shows the dimmed display and the one-minute clips at `Critical` |

## 2. Why the policy layer is testable at all

`ThermalPolicy`, `StorageBudget`, `RecordingProfileSelector`, `DeviceTierScorer`,
`ImpactDetector`, `ProtectionPlanner`, `SegmentPlanner`, `PreviewFit`, `SpeedFilter`,
`PowerPolicy` and `RecoveryPolicy` import **nothing** from `android.*`. They take value types in and return value types
out.

That is the deliberate architectural choice that makes most of the 1,266 tests possible
without a device, and it means the questions a dashcam actually gets wrong — *when* does it delete, *when*
does it reduce quality, *which* segments does an event protect, *is* that spike a collision — are
all answered by code that is exhaustively exercised on every push.

## 3. Compose UI tests that run on the JVM

153 of the 1,266 are real Compose UI tests: they compose the production composables, read the
semantics tree, and perform clicks. They live in `src/test` under Robolectric rather than in
`src/androidTest`, which is a deliberate trade:

**What that buys.** They run on every CI push, in seconds, with no emulator. UI regressions in
the parts that matter — a stop button that says "start", a lost content description, a caption
that stops saying "recording is not cropped" — are caught by the same job that runs the unit
tests.

**What it costs.** Robolectric draws nothing. There are no real font metrics, no real pixels, no
real gesture timing and no GPU. So these tests verify **semantics, structure and behaviour**, not
appearance. A layout could be visually broken and still pass. MapLibre's native map cannot run
here at all, which is why the location reminder screens take their map as a slot: the tests
compose everything around it, and the map's own behaviour is in the manual plan (§6.12).

Three specification requirements are pinned by these tests in particular:

* **§5, the display-only guarantee.** `VideoOverlayChromeUiTest` asserts that the caption reads
  "display only, recording is not cropped" whether or not the preview is currently cropping, and
  that the zoom control's content description also says "Display only". This is the requirement
  most likely to rot silently, because nothing breaks when the wording drifts.
* **§41/accessibility.** Status chips deliberately collapse to a single accessibility node
  (`clearAndSetSemantics`), which means the content description *is* the contract. Every chip's
  description is asserted verbatim.
* **§42, four themes.** `ThemeUiTest` asserts OLED is `Color.Black` in every surface role, that
  it keeps Dark's content colours and status palette, and that it stays black even with dynamic
  colour on — so OLED cannot decay into "dark with different greys".

## 4. Lint

```bash
./gradlew :app:lintDebug        # abortOnError = true
./gradlew :app:lintVitalRelease
```

Clean against a baseline of exactly four reviewed categories, so a *new* lint error fails the
build. `docs/build.md` §10 lists each category and why it is there.

Five `RestrictedApi` errors were found during development and **fixed rather than suppressed** —
each was a genuine API-hygiene bug that would have broken on a CameraX upgrade
(`cameraInfo.cameraState` in place of the restricted `addCameraStateListener`,
`setSurfaceProvider(null)` in place of a restricted preview-disable path, and the removal of
`setRequiredFreeStorageBytes`).

## 5. What is **not** tested

### 5.1 No instrumentation tests exist

`src/androidTest` is empty. The CI workflow has an opt-in emulator job
(`.github/workflows/android.yml`, `workflow_dispatch` only) that runs
`connectedDebugAndroidTest` — **and it currently has nothing to run.** That is stated here rather
than left to be discovered.

Instrumentation tests are the right tool for the paths that need a real filesystem, a real Room
database or real hardware, and those paths are consequently unverified end to end:

| Path | Why it needs a device or emulator |
| --- | --- |
| `StorageReconciler` against files a real muxer wrote | its repairs run under Robolectric against hand-built MP4 structures (`StorageReconcilerTest`); against real recordings, and a real card that is slow to mount, it has no recorded test result |
| Salvage of a clip truncated by a phone's own muxer | salvage is checked end to end in the build container on clips made with `ffmpeg` (H.264 and HEVC, frames decoding to pictures identical to the original — `Mp4SalvageTest`, `StorageReconcilerTest`). It has **not** been checked against a file a phone's muxer left behind; its layout is followed from the muxer's documented behaviour, not from a sample. Nor has the decode check of a donor-configured copy run on a phone's own decoder |
| `Mp4Inspector` against real files | needs files a real muxer wrote, including a genuinely truncated one |
| Map download → install → render | needs the network, the filesystem and a GPU. The *verification* step and the downloader's size rules are unit tested (`PmtilesArchiveTest`, `MapDownloaderTest`); the install and render steps are not |
| `RecordingController`'s segment loop, recovery and stall watchdog | needs a camera. The rules are unit tested — clip targets, the early close and the stall thresholds (`SegmentTargetsTest`), the recovery schedule, the failure classification and the wake-lock rule (`RecoveryPolicyTest`, `RecordingUiStateTest`), the notification wording (`RecordingNotificationContentTest`) and the ordering of Stop against Start (`RecordingControllerStopTest`). **The controller's rollover itself — preparing the next clip before stopping the current one — has no controller-level test**, and the gap it leaves between clips has no recorded measurement |
| The resume prompt after a process kill, closing the clip at shutdown, and closing it on a crash | need a real kill, a real shutdown broadcast and a real crash; the journal behind the prompt (`SessionJournalTest`) and the crash handler's rules (`CrashFinalizerTest`) are tested |
| Over the lock screen | the gate's rules and every gated action are tested against a fake unlock (`RoadguardDestinationsTest`, `GalleryLockUiTest`, `StorageLockUiTest`, `MainScreenGatedActionsTest`); the real keyguard prompt is not |
| The screen saver's brightness and the black screen on a phone | the rules are tested (`ScreenSaverPolicyTest`, `ScreenSaverUiTest`); what a real window does with the brightness override is not |
| The foreground service surviving screen-off | needs a device; an emulator does not model vendor process-killing |
| Opening or sharing a GPX track in another app | needs another app to receive it. The writer itself, the point filter and the renaming are unit tested (`GpxWriterTest`, `TrackPointFilterTest`) |
| `TripRepository`, the reconciler's four trip steps, `StorageManager.pruneEmptyTrips` | need a real Room database and filesystem end to end; the rules they apply (`TripAssembler`, `TripNaming`, `PlaceRanking`) are unit tested |
| Place lookup against the real archive on a phone | the reader and decoder are tested against a hand-built archive, and decoded the published archives during research over HTTP; on a phone they have no recorded test result |

### 5.2 Real use, but no recorded measurements

Roadguard has been installed on real phones and driven with many times, so starting the app and
recording a drive have been exercised in real use. What does not exist is a written record: no
test log and no instrumented measurement. In particular, **none** of the following has a recorded
observation or figure:

* the size of the gap at a segment rollover, now that the next clip is prepared first;
* an early close after an event, or a clip cut off on a phone and then salvaged;
* a number plate read from a recording at the default quality;
* battery-safe mode on a charger too weak to keep up;
* the screen dimming, or going black, and what it saves;
* the loop deleting an old segment;
* an event being detected and footage protected;
* the map rendering from the PMTiles archive;
* recording continuing with the screen off;
* recording recovering after another app takes the camera, or a card is removed and reinserted;
* battery-safe mode's effect on real power draw;
* the thermal ladder responding to real heat;
* any battery, frame-rate or throughput figure.

`docs/benchmarking.md` §4 lists these as gaps and offers **no estimates** for any of them.

### 5.3 No screenshots

`docs/screenshots/` contains a procedure, not images. None has yet been captured from a real phone
and added, and fabricating one would be a straightforward lie about the product, so none exists.
See `docs/screenshots/README.md`.

### 5.4 Thermal figures are simulated; none has been recorded

The thermal harness produces five named scenarios, and everything it produces is tagged
`[simulated]` from the reading through the diagnostics screen to the exported report — where the
report's first line says so in words. **No physical thermal validation has been recorded.**
`docs/thermal-management.md` §7 is the procedure for doing it.

### 5.5 Event thresholds have no recorded drive data

`SensorTraceTest`'s traces are synthetic — constructed from the physics the discriminators are
designed around. They prove the classifier behaves as designed on inputs shaped like the ones it
expects. They do not prove those shapes match a real car, a real cradle or a real collision.
`docs/event-detection.md` §9 is the procedure.

### 5.6 Parking thresholds have no recorded drive data either

Every number in `ParkingTuning` — the 0.10 m/s² stillness line, the 0.12–2 m/s² band that counts
as driving off (for 3 of the last 5 seconds), the 25° pose tolerance, the GNSS radius and
speeds — is reasoned from sensor
physics and published accelerometer noise figures, not measured in a car. The unit tests prove
the logic does what the numbers say; only a drive can say whether the numbers are right. Two
platform behaviours are also unverified: that a `camera` foreground service which has released
the camera may reopen it from the background after half an hour parked (the research says it may,
§2 of `docs/research/android-platform-restrictions.md`), and that the parked watch's wake lock
keeps the accelerometer flowing once the phone has dropped into Doze. The Diagnostics *Parking*
section shows the live evidence for tuning, and §6.11 below is the test plan.

### 5.7 Location reminders have no recorded listening test

The decision logic, persistence and lifecycle are tested on the JVM; no check of the sound by a
person or a device has been recorded. Unverified: that the chime is pleasant and audible in a
car at a typical media volume; that `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` plays on vibrate and
routes to a connected car as described; that audio focus is granted to a parked session's
foreground service with the screen off on Android 15 and 16; that a chime scheduled with the
screen off plays on time under the parked watch's wake lock; and that the map picker's centre
marker sits exactly over the camera target MapLibre reports. §6.12 is the test plan.

## 6. Manual test plan for someone with a device

In priority order. Items 1–4 are the ones that would find a real bug fastest.

### 6.1 Recording reliability

1. **Two-hour continuous recording** on Auto, map on, screen on, on a charger, in the sun.
   Success is: no gap in the segment sequence, no truncated file, no stall. Capture a Diagnostics
   export every 5 minutes.
2. **Same with the screen off** after two minutes. This is the realistic case and the one where
   the wake lock and the FGS camera grant are load-bearing.
3. **Segment continuity.** Record a stopwatch or a flashing LED across several rollovers and count
   the missing frames.
4. **Rotate the phone mid-recording** repeatedly. Expect: the rotation applies from the next
   segment, no interruption, no truncated file, correct orientation in every file.
5. **Kill the app while recording** (`adb shell am force-stop`). Restart. Expect: the in-progress
   file is either indexed as playable or quarantined with a stated verdict, never silently lost;
   if quarantined, a rebuilt copy shortly afterwards, which the player says was recovered, or a stated refusal (item 67
   in §6.13).
6. **Pull the charger** while recording, with each of the four disconnect behaviours.

### 6.2 Preview versus recording

7. Cycle every preview-zoom value while recording. **Open the resulting files on a desktop and
   confirm the framing is identical across all of them.** This is the §5 guarantee, and it is the
   one test only a device can perform.
8. Set recording zoom to 1.5×, record, and confirm the file *is* narrower — the two controls must
   be visibly different things.
9. Check the preview in both orientations, with the map on and off, and confirm the caption
   matches what is on screen.

### 6.3 Storage

10. Fill the volume to just above the reserve and start recording. Expect a refusal with a clear
    reason, not a failure mid-recording.
11. Let the loop reach its budget and confirm the oldest unprotected segment is deleted and the
    newest two never are.
12. Protect footage until it exceeds 2 GB and confirm the warning.
13. **Eject a microSD card mid-recording.** Expect *Reconnecting* with the card message, no
    fail-over to internal storage, and recording to resume by itself once the card is reinserted.
14. Delete the Room database file and restart. Expect every file adopted and protection restored
    from sidecars.

### 6.4 Events

15. Firm taps on the cradle at each sensitivity, watching the near-miss list — this calibrates
    intuition for what the detector sees.
16. Speed bumps at normal road speed. Expect rejections labelled "vertical-dominated".
17. Pick the phone up while recording. Expect a rejection labelled "phone appears to have been
    handled".
18. Manual protect during a rollover, then verify both adjacent segments are protected.

### 6.5 Thermal

19. The 90-minute procedure in `docs/thermal-management.md` §7, per device and per profile.
20. Drive the harness through all five scenarios and confirm every mitigation applies, that
    recording never stops, and that reconfiguration only lands on a segment boundary.

### 6.6 Offline map

21. First-run install on Wi-Fi. Then **aeroplane mode, with the SIM removed**, and confirm the map
    still renders and follows the vehicle.
22. Kill the app mid-download and restart. Expect a resume, not a restart.
23. Corrupt the installed archive and restart. Expect a clear failure and a re-install path.

### 6.7 Permissions and privacy

24. Deny every permission and confirm each blocker message is specific and offers its action.
25. **Confirm the microphone permission is never requested until microphone recording is enabled.**
26. Capture the app's traffic with a proxy for an hour of recording with weather off. Expect
    **zero** requests. With weather on, expect only rounded-coordinate calls to
    `api.open-meteo.com`.

### 6.8 UI

27. Every screen in portrait and landscape, in all four themes, at the largest system font scale
    and with display size at maximum.
28. TalkBack over the whole driving screen.
29. Rotate on every screen and confirm no state is lost.

### 6.9 Trips and tracks

30. Record two short drives with recording stopped for **more than two minutes** between them, and
    a third started **within two minutes** of the second ending. Expect two trip cards, the third
    drive folded into the second.
31. With the offline map installed, expect each trip named from its ends: suburbs across town
    ("Harrison → Braddon" with "Canberra" underneath), cities when the drive crosses between two.
    Note any trip whose name reads wrong, with its start and end coordinates: the radii in
    `PlaceRanking` are the knob.
32. Uninstall the map, record a trip, expect a time-based title and the hint; reinstall the map,
    open Recordings, expect the name to appear without any further action.
33. Tap **Open GPX track** with CoMaps or Organic Maps installed. Expect the chooser to offer it and
    the track to open under the trip's name. Uninstall both and tap again: expect the share sheet
    and the explanatory message, not an empty chooser.
34. Kill the app mid-drive (`adb shell am force-stop`) and relaunch within two minutes. Expect the
    same trip to continue and its GPX file to grow rather than a second file appearing.
35. Turn **Save a GPX track of each trip** off mid-drive and on again. Expect the track to stop
    growing and then resume into the same file.
36. Delete every clip of a trip. Expect the trip card and its `.gpx` file to disappear together;
    delete all but one protected clip and expect both to remain.
37. Upgrade an install that has clips from before this version. Expect them grouped into trips on
    the next start, with names once the map is present, and no clip missing from the list.

### 6.10 Recovery, shutdown and battery

38. Open the stock camera app, or start a video call, for ten seconds while recording, then close
    it. Expect *Reconnecting* at once, recording back within a couple of seconds of the other app
    closing, and the clip from before the interruption playable.
39. Hold the camera the same way for more than 30 seconds. Expect one "Recording interrupted"
    alert, cleared once recording has run cleanly again for about 20 seconds.
40. Leave another app holding the camera for ten minutes, screen off, unplugged. Expect Roadguard
    to stop holding its wake lock after five minutes (`adb shell dumpsys power | grep Roadguard`),
    and to resume within about a minute of the screen coming on with the camera free.
41. Kill the process while recording. For a debug build:
    `adb shell run-as io.github.tunlezah.roadguard.debug kill -9 <pid>`. (`am force-stop` does not
    exercise this, because it also cancels the service restart.) Expect a "Recording was
    interrupted" notification within a few seconds, and a tap on it to reopen the app and start
    recording.
42. Switch the phone off mid-clip. After it restarts, expect that clip to be playable rather than
    quarantined.
43. Turn Battery Saver on while recording. Expect the notification to say *Battery-safe mode*, the
    next clip to be 720p30 or lower, and the screen to be allowed to time out. Then toggle Battery
    Saver every ten seconds for two minutes: expect no profile change at all. Clips recorded in
    battery-safe mode should be at most a minute long.
44. Revoke the location permission in system settings, reopen Roadguard with location still on in
    its settings, and start recording. Expect recording to start without location, not a crash
    or a silent failure.
45. **Let the battery run flat while recording**, unplugged, screen off. Expect recording to stop
    at 3 % with a "stopped recording" alert, the last clip playable, and every earlier clip still
    listed after the phone restarts. Then pull the battery (or hold power off) mid-clip at a
    higher level: expect exactly one quarantined clip, rebuilt into a playable copy that the player says was recovered
    unless salvage states a reason to refuse, and nothing else missing.
46. With a microSD card selected, reboot and open Roadguard within seconds of unlocking. Expect
    the recordings list intact, or "missing" entries that come back on the next start, never an
    empty list with files still on the card.
47. Open a clip, rotate the phone, press Home mid-playback and come back. Expect playback to
    continue across the rotation and to resume paused at the same position from the background.
    Open a clip that is still being recorded: expect "still being recorded", not "damaged".

### 6.11 Parking

48. Record, park, switch the engine off and leave the phone in its cradle. Expect *Parked* after
    ten minutes (Diagnostics → Parking shows the count), the last clip playable, the camera
    indicator gone, the screen allowed to time out, and `adb shell dumpsys power | grep Roadguard`
    still showing the wake lock.
49. Drive off within the next 30 minutes, screen off. Expect recording back within about ten
    seconds of moving, with no countdown, and a new trip unless you left within two minutes.
50. Park again and connect power (ignition on) without moving. Expect recording at once.
51. Park, take the phone out of its cradle and walk around with it, and put it down flat on a
    table. Expect it to stay *Parked*: none of that is the car moving.
52. Park and do not come back. Expect Roadguard to switch off after 40 minutes in all: the
    ongoing notification gone and a silent "Recording stopped while parked" one in its place, no
    wake lock, and a tap on that notification to open the app recording.
53. Sit in a stationary car with the engine idling for 15 minutes. Note whether it parks —
    Diagnostics shows the vibration it measured — and report the figure; idle vibration is the
    reading most likely to need tuning.
54. Stop at a long red light or a level crossing. Expect nothing at all: no pause is possible in
    under five minutes, and none by default in under ten.
55. Park in an underground car park, where there is no GNSS fix. Expect it to park all the same,
    on the accelerometer alone.

### 6.12 Location reminders

56. Add *Home* on the map with a 100 m radius. Record, drive home, park in the driveway and leave
    the phone in its cradle. Expect the three-ding chime when the status turns *Parked* (ten
    minutes by default; set *Pause after* to five to test faster), then once a minute, screen on
    or off. The notification says "Parked at a reminder place", never "Home", and offers
    *Silence reminder*; the banner on the driving screen names Home only while the phone is
    unlocked.
57. Tap *Silence reminder* on the lock screen. Expect silence for the rest of the stop; drive
    round the block and park again, and expect the chime again.
58. Drive slowly through Home's circle without stopping, and wait at a red light inside it.
    Expect nothing.
59. Park at Home with music playing over Bluetooth to the car, then with the phone on vibrate,
    then during a phone call. Expect the music to dip for the chime, the chime to sound on
    vibrate, and nothing during the call.
60. While it is chiming, drive off. Expect the chime to stop within seconds of recording resuming.
61. While it is chiming, switch the place off, then delete a second place you are inside, then
    switch reminders off: each should stop it at once.
62. Park at Home and wait out the watch period. Expect the chime to stop when Roadguard switches
    itself off, and `adb shell dumpsys audio` to show no Roadguard track or focus afterwards.
63. Park in an underground car park inside a place's circle. Expect no chime, and Diagnostics →
    *Location reminders* to say no sharp fix was available.
64. Edit a place: move the map, change the radius to *Custom* 75 m. Expect the circle to follow
    the marker as you pan, and the list and overview map to show the new position after saving.

### 6.13 Drive checks: what only a real drive can confirm

None of these has a recorded result yet.

65. **The changeover between clips.** Record across several boundaries and look for a visible gap
    or a missing second between the end of one clip and the start of the next.
66. **Early close.** Tap Protect while driving. About ten seconds later a new clip should begin,
    and the closed clip should play to its end.
67. **Kill and recover.** Force-stop the app mid-clip (or let the battery die), reopen it, and
    check that recording can start at once; that the cut-off clip is listed as missing at first
    and shortly afterwards plays, with the player saying it was recovered; and what the start-up
    notes in Diagnostics say. While the cut-off clip is being rebuilt a new recording is already
    running: check that the new recording has no stutter or dropped section during the rebuild.
    (The rebuild copies a whole clip and may decode one frame while the camera is encoding; nothing
    about that has been measured.)
68. **Plates.** At the default quality, read the plate of a car about 10 m ahead in daylight, at
    dusk and at night, from the recorded file.
69. **Weak charger.** On a low-current USB port with the battery near the threshold, check that
    battery-safe mode comes on and does not flip back and forth.
70. **Heat.** On a hot day in a cradle, note the thermal level in Diagnostics, and that the banner
    appears and the screen dims; check that clips at `High` are still full resolution.
71. **Auto-start.** Leave the app and return (recording starts). After a power-disconnect stop,
    let the screen sleep, then on battery wake it without unlocking (recording does not start),
    then unlock (recording starts). In a cradle on permanent power, wake the screen after the
    parked watch has switched Roadguard off (recording starts). Connect power with the screen off
    (*When power is connected* decides: recording starts, or a prompt).
72. **Screen saver.** Dim and Black modes; the waking touch presses nothing; a dialog left open
    does not dim.
73. **Locked phone.** With the phone locked, try each gated action and check it asks for the
    unlock.

## 7. How to add a test

* **A decision** — a threshold, a ladder, an arithmetic rule — goes in the pure policy layer and
  gets a JVM unit test. If it is hard to test, it is in the wrong layer.
* **A UI contract** — a content description, a state-to-control mapping, a caption that must not
  drift — goes in `src/test` as a Robolectric Compose test, following the existing `*UiTest`
  files.
  Note that Compose's test rule allows **one `setContent` per test**; compose all the states you
  need in a single composition, or split the test.
* **A schema change** ships with a migration in `RoadguardMigrations` and a case in
  `RoadguardMigrationTest`, which validates it against the JSON Room exports under
  `app/schemas/` (copied into the debug build's assets for exactly this purpose).
* **Anything needing a real filesystem, database, camera or GPU** goes in `src/androidTest`. The
  emulator job is already wired and waiting for its first test.
