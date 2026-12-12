# Roadguard architecture

Roadguard is one Gradle module (`:app`) containing a hand-wired dependency graph, a
foreground-service-owned recorder, and a set of deliberately Android-free policy objects that
hold every decision worth arguing about.

The organising idea is simple: **the recorder must never be blocked, cancelled or reconfigured
by anything else in the app.** Everything below follows from that.

---

## 1. Layers

```
                       ┌──────────────────────────────────────────────┐
   Compose UI          │ MainActivity → RoadguardApp → screens        │
   (may die at         │ MainViewModel, SettingsViewModel, …          │
    any moment)        └───────────────────┬──────────────────────────┘
                                           │ observes StateFlow, sends intents
                       ┌───────────────────▼──────────────────────────┐
   Process-lifetime    │ RoadguardContainer (service locator)         │
   singletons          │ SettingsRepository  StorageManager           │
                       │ ThermalMonitor      LocationEngine           │
                       │ PowerMonitor        MapRepository            │
                       │ WeatherRepository   DiagnosticsCollector     │
                       │ ProtectionCoordinator  DeviceCapabilityProbe │
                       │ TripRepository      OfflinePlaceLookup       │
                       │ ReminderLocationRepository                   │
                       │ LocationReminderMonitor (observes only)      │
                       └───────────────────┬──────────────────────────┘
                                           │
                       ┌───────────────────▼──────────────────────────┐
   The recorder        │ RecordingService (LifecycleService, FGS)     │
   (owns the camera)   │   └── RecordingController                    │
                       │         └── CameraSession → CameraX          │
                       └───────────────────┬──────────────────────────┘
                                           │ asks
                       ┌───────────────────▼──────────────────────────┐
   Pure policy         │ ThermalPolicy  StorageBudget  SegmentPlanner │
   (no Android at all) │ RecordingProfileSelector  DeviceTierScorer   │
                       │ ImpactDetector  ProtectionPlanner  PreviewFit│
                       │ SpeedFilter  PowerPolicy  TripAssembler      │
                       │ TripNaming  PlaceRanking  TrackPointFilter   │
                       │ RecoveryPolicy  LocationReminderEngine       │
                       │ ParkedPositionEstimator  ChimeSynth          │
                       └──────────────────────────────────────────────┘
```

The bottom layer is the important one. `ThermalPolicy`, `StorageBudget`,
`RecordingProfileSelector`, `DeviceTierScorer`, `ImpactDetector`, `ProtectionPlanner`,
`SegmentPlanner`, `PreviewFit`, `SpeedFilter`, `PowerPolicy` and `RecoveryPolicy` import nothing
from `android.*`. They take value types in and return value types out. That is why the
@@TESTS@@ JVM unit tests can exercise the whole decision surface of the app — the thermal ladder, the storage
arithmetic, the event discriminators, the recovery schedule — in a few seconds, with no device.

## 2. Why a hand-written container instead of Hilt

`core/RoadguardContainer.kt` is about 400 lines, most of it `by lazy`. This is a deliberate choice, not
an omission:

* the app is a **single module** with roughly a dozen process-lifetime singletons and no
  runtime scoping finer than "the process";
* **start-up order matters** in one place that a DI graph would obscure: storage must be
  reconciled before the recorder can index a segment. Explicit code says that; a set of
  generated bindings does not;
* an annotation processor costs build time and APK size for a graph this shape;
* everything is `lazy`, so opening the app to look at the map does not construct the camera
  capability probe, and constructing the container has no side effects beyond creating a
  coroutine scope.

The scope uses `SupervisorJob`, so a failure in weather, maps or diagnostics cannot cancel the
recorder.

## 3. Recording: who owns the camera

**The service owns the camera, not the Activity.** `RecordingService` is a
`LifecycleService`, and `CameraSession` binds CameraX use cases to *the service's* lifecycle.
The Activity is a viewer: it attaches a surface provider when it wants a preview and detaches
it when it does not. Rotating the phone, backgrounding the app or turning the screen off does
not touch the recording.

Two platform facts shape this (`docs/research/android-platform-restrictions.md`):

1. A `camera`-typed foreground service can keep the camera open with the screen off, but it
   **must be promoted from a resumed, visible Activity**. That visibility at promotion time is
   what latches the process's while-in-use camera grant for the life of the service.
2. Consequently there is no legitimate way to start recording from `BOOT_COMPLETED` on
   targetSdk 35+. Roadguard does not pretend otherwise; auto-start is "start each time the
   driver returns to the app, or when power is connected while the app is open", and the UI
   says so. Power connected while the app is in the background is remembered and acted on when
   the app next comes forward.

A `camera` FGS keeps the *process* important but does not keep the *CPU* awake, so the service
holds a `PARTIAL_WAKE_LOCK` for exactly as long as `RecordingUiState.holdsWakeLock` says: from
the moment a start begins until the session's last MP4 has been finalised. That is later than
"recording" ends, on purpose: a file without its closing index is unplayable, and a low-battery
stop with the screen off is exactly when the CPU would otherwise sleep in between. The lock
carries a 60-minute timeout that is renewed every 10 minutes while it is needed — re-applied on a
five-minute timer as well as on every state change, so a long quiet stretch such as a parked
watch cannot outlive it — and a crashed component cannot leak it for longer than an hour. On
battery, recovery holds it for at most five minutes; on external power, for the whole recovery
(§3.2). Each finished clip is flushed to the storage medium before its index row is marked
complete, so a power failure moments after a clip closes cannot leave a "complete" row for a file
with no index (`docs/storage.md` §6).

Three more platform facts shape the service:

* **Foreground-service types follow the permissions.** On Android 14+ `startForeground` throws
  for any type whose runtime permission is not held. `ForegroundServiceTypes` claims `location`
  and `microphone` only when both the setting and the permission allow, and the service falls
  back to `camera` alone rather than failing. It used to claim `location` whenever the setting
  was on — the default — so a driver who declined location during setup got a service that
  could never record. Types are widened only while the app is visible, the one time Android
  allows it.
* **A killed process cannot resume recording by itself.** `START_STICKY` restarts the service
  with no intent, in the background, where the camera cannot be reopened. `SessionJournal`
  remembers whether a session was running; if it was, the restarted service posts a one-tap
  "resume recording" notification (the tap opens the Activity, which may start the camera) and
  stops itself, rather than sitting in the foreground with a notification and no recording.
* **Shutdown.** The service listens for `ACTION_SHUTDOWN` and spends up to six seconds of
  Android's shutdown allowance closing the current file, so switching the phone off does not
  truncate the last clip.
* **The service stops when the session is over.** A `camera` foreground service that outlived
  its recording would keep the process's camera grant, keep the sensor/thermal/orientation and
  tick loops running, and could be told to record again by a power event — which is how a phone
  that was stopped keeps recording in the background. So once the recorder is idle and no clip is
  still being finalised, the service leaves the foreground and stops itself (`ServiceStandDown`,
  which is pure and tested); `onDestroy` then releases the wake lock and detaches the controller,
  turning those listeners off. A parked session (§3.4) is still a session, so its service stays,
  for the watch period only. A later start makes a fresh service. Power monitoring is the one
  thing kept process-lifetime (a single sticky-broadcast receiver, no polling), because "start
  when power is connected **while the app is open**" is owned by the Activity — the only place a
  camera service may legally be promoted — not by a service lingering between drives.
* **An explicit Stop is remembered.** Pressing Stop latches a flag in `SessionJournal` that both
  automatic starts (coming back to the app, vehicle power) honour: neither fires again until the
  driver records by hand, which clears it (`AutoStartPolicy`). A device shutdown or a low-battery
  stop is not a driver's Stop and does not latch it.
* **Auto-start is considered once per return to the app.** The activity shows over the lock
  screen, so every screen-off and screen-on is an activity stop and resume with Roadguard never
  having left the top, and not every resume is a return. A return is any of: opening Roadguard
  (a new activity); coming back to it after another app or the home screen covered it; unlocking
  the phone while Roadguard is showing; or the screen waking with Roadguard showing, either while
  the phone is on external power that was already connected when the screen went off (a phone
  left in its cradle on permanent power: waking it is enough) or on a phone with no lock screen at
  all. On battery, the screen merely lighting up with Roadguard shown over a still-locked lock
  screen is **not** a return, so a recording that a power or parking rule ended is not restarted
  by a stray screen wake; unlocking, or tapping Record (which needs no unlock), starts it. Power
  connected while the screen was off is not a return either: it is the separate power-connected
  trigger, decided by *When power is connected*. A cold launch that finds the phone already on
  power does not count as power being connected.
* **A crash closes the clip first.** `CrashFinalizer`, installed first in
  `RoadguardApplication.onCreate`, is an uncaught-exception handler that asks the recorder to stop
  and waits up to 2.5 s for the open clip to be finalised, then hands the exception to the
  previous handler unchanged. The session token is advanced before the stop, so nothing queued
  behind the crash can start another clip. It cannot help with a native crash, a kill by the
  system or a power loss: no handler runs for those, and start-up salvage
  (`docs/storage.md` §6.1) is what deals with the clip they cut off.

### 3.1 The segment loop

```
startSegment() ──► Recorder.start() ──► VideoRecordEvent.Status … ──► rollover due?
      ▲                                                                    │ yes
      │                                                                    ▼
      │                                        prepareSegment(): next file, index row, rotation
      │                                          (the current clip is still recording)
      │                                                                    │
      └──────────────── onFinalize(previous) ◄──── stop() then launchSegment(), no suspension between
```

Rollover prepares first. While the closing clip is still recording, `prepareSegment` creates the
next file, writes its index row and fixes the rotation it will carry; only then is the current
recording stopped and the next one started (`launchSegment`), with no suspension between the
two. CameraX's `Recorder` state machine explicitly queues a start issued while it is `STOPPING`
and services it on finalize; that is the minimum-gap path AndroidX offers, and the gap is the
recorder's own rather than the recorder's plus a database write and two thread hops. A small
gap remains unavoidable — the video `MediaCodec` is stopped and the next segment needs a fresh
keyframe — and `docs/testing.md` records that this gap has no recorded measurement. When a
profile change is waiting, the closing file is given a moment to finalise before the camera is
rebound, because a rebind stops everything bound to the camera.

**How long a clip runs** (`SegmentTargets`). The target is the driver's segment length, with two
exceptions that only ever shorten the clip that is open, never the setting:

* **After an event.** When an impact is accepted or the driver protects by hand, the clip being
  recorded is closed 10 s later (`EVENT_TAIL_MS`), so the moment is on the disk in a playable
  file even if the phone does not survive what follows. At most one early close per 60 s
  (`EARLY_CLOSE_COOLDOWN_MS`), so a rough road cannot cut the drive into ten-second fragments.
  Protection still covers the closed clip and the ones after it by time overlap (§11).
* **When the phone may die without warning.** In battery-safe mode and at thermal `Critical`,
  clips are capped at 60 s (`ThermalPlan.maxSegmentSeconds`), and the cap applies to the clip
  already running as soon as it appears. A cap is never shorter than 20 s. The segment-length
  setting itself is not changed.

Both values are reasoned, not instrumented.

`SegmentPlanner` decides *whether* to roll over, from one prioritised set of reasons:

| Priority | Reason | Why it wins |
| --- | --- | --- |
| 1 | `RecorderError` | something is already wrong; act now |
| 2 | `SegmentComplete` | the ordinary case |
| 3 | `Reconfiguration` | a queued profile change (thermal, settings) |
| 4 | `StorageCleanup` | trimming can wait for a boundary |

`MIN_SEGMENT_MS = 20_000` guards against a pathological loop of 1-second files.

**Reconfiguration only ever happens at a segment boundary.** A thermal step-down or a settings
change is *queued*, and applied when the current file closes. Nothing in Roadguard rebinds the
camera mid-segment, because rebinding mid-segment means a truncated file.

### 3.2 Failure handling

A session ends only when the user, the power policy, a nearly flat battery or a long stay parked
(§3.4) ends it. Anything else that stops the frames moves the recorder to `Recovering` —
"Reconnecting" on screen and in the notification — and `RecoveryPolicy` brings it back:

| Failure | Detected by | Recovery |
| --- | --- | --- |
| Camera lost to another app, or an error CameraX recovers from | `Finalize` with `ERROR_SOURCE_INACTIVE` | wait for CameraX to reopen the camera and resume the moment it does; every third attempt rebinds anyway |
| Encoder or muxer failure; the recorder refuses a segment | a `Finalize` error, or `start()` throwing | rebuild the camera session |
| Frames stop with no error at all | the watchdog, every 2 s: no progress for 10 s once a recording has produced frames, or 15 s while it waits for its first | stop the recording and rebuild the camera session |
| A configuration the camera refuses | the bind failing | fall back to 720p30, then 480p30, with no stabilisation, HDR, second camera or burn-in, and remember the refusal for the session |
| Storage full, nothing left to trim | `ERROR_INSUFFICIENT_STORAGE` | trim, then retry once there is room |
| Storage missing, typically a card removed | the next file cannot be created | retry until the volume is writable again |
| A recording that ends by itself within 3 s | a normal `Finalize` for the active segment | treated as a failure, so a recorder that finalises every start at once cannot spin the loop |

The schedule is 1, 2, 4, 8 and 15 seconds, then once a minute for as long as the session lasts.
It used to give up after five consecutive failures — about thirty seconds — which turned every
transient problem longer than half a minute into the end of recording for the rest of the drive.
The driver is alerted after 30 seconds of reconnecting. On battery the wake lock is held for the
first five minutes of an episode; after that, attempts continue only while something else has the
phone awake, so a long outage cannot become a long battery drain. On external power it is held
for the whole episode (`RecoveryPolicy.holdsWakeLock`). An episode ends once a restarted
recording has run cleanly for 20 seconds.

A file that finalised with an error is *inspected*, not written off. CameraX documents that a
recording which ran out of space still produces a valid file, so only a file `Mp4Inspector`
cannot play is quarantined.

### 3.3 Threading

All controller state belongs to one serial dispatcher
(`Dispatchers.Default.limitedParallelism(1)`), so recorder events, sensor samples, location fixes,
the tick, settings, thermal and power changes are handled one at a time. The recorder's per-frame
status callback is the one exception: it runs on the recorder thread, touches only volatile fields
and the atomic state, and posts real work to the serial dispatcher. It publishes progress every
five seconds rather than on every frame. Publishing thirty times a second used to rebuild and
re-post the foreground notification for every encoded frame, which Android throttles to a few a
second and partly drops.

Every operation that can start, stop or rebind the camera — start, stop, rollover, recovery, the
watchdog — holds one mutex and carries the session token it began under. Stop, detach and
shutdown bump the token before anything else, so work belonging to the old session abandons at
its next step. A Stop pressed during the start-up countdown, or landing mid-rollover, therefore
can never be followed by a segment nobody asked for. A recovery attempt that has begun is never
cancelled part-way; only one still waiting out its delay is replaced, because cancelling mid-bind
would leave the camera bound to a configuration the controller has no record of.

The ten long-lived collectors that drive the recorder — settings, thermal, power transition,
battery, camera error, camera open, location, rotation, the tick and the watchdog — are each
supervised on their own (`SupervisedCollector.kt`). One that throws is logged and restarted after
1 s; one restarted five times within a sliding minute is left down and logged as an error. A
failure in one no longer cancels the others.

### 3.4 Parking: pausing a recording that has stopped moving

A car parked for an hour does not need an hour of footage of a car park. So a session goes
through three tiers, decided once a second by `ParkingPolicy` (pure, tested):

| Tier | When | What runs | What it costs |
| --- | --- | --- | --- |
| **Recording** | the vehicle is moving, or has not been still for long | everything | the usual |
| **Parked** (`RecorderStatus.Parked`) | still for *Pause after* (10 min by default) | the foreground service, its wake lock, and the accelerometer at 25 Hz — nothing else | camera, encoder, GNSS, gyroscope and screen-on all released |
| **Asleep** | parked for *Watch for* (30 min by default) without moving | nothing: the session has ended and the service has stood down | nothing |

**Deciding that the vehicle is still** is `StillnessTracker`'s job, and it is deliberately
lopsided, because pausing a recording that should have carried on loses footage while recording
a stationary car only costs battery:

* **The accelerometer must positively show stillness for the whole period.** Each second's
  samples are reduced (`MotionMeter`) to a vibration figure — the three-axis standard deviation of
  linear acceleration with each axis's mean removed, so a fused sensor's constant bias reads as
  still — and the direction of gravity. Sustained shaking (5 of the last 10 seconds above
  0.10 m/s²) or the phone turning restarts the count; a door closing or a gust is a second or two
  and does not. With no motion data at all the vehicle is never judged still, and a hole in the
  data restarts the count: what was not seen cannot be vouched for.
* **GNSS can only veto.** A filtered speed of 9 km/h or more, or a position further from where
  the still period began than both fixes' accuracies plus 25 m (and never less than 40 m), counts
  as movement — but only on two consecutive fixes, because a parked receiver wanders by tens of
  metres and reports a few km/h now and then. Positions vaguer than 30 m are ignored. GNSS is not
  required, because there is none in an underground car park, where the accelerometer has to be
  enough.

**Parking** is a stop's teardown that leaves the session running: the clip is finalised while
the camera is still bound, the trip is closed and named, and the camera, encoder and GNSS are let
go. The session and its `camera` foreground service carry on, and that is the point: the service
was promoted from a visible Activity, and only while it keeps running may the camera be reopened
without the app on screen (§3). The screen is allowed to sleep, as in battery-safe mode.

**Resuming** happens on any of: the `MovementWatch` seeing the car move off — sustained moderate
shaking (3 of the last 5 seconds between 0.12 and 2 m/s², the phone not turning) *with the phone still
sitting within 25° of the pose it was parked in*, which is what stops a driver who took the phone
with them from starting a recording in their pocket; GNSS at 18 km/h or more on three consecutive
fixes, whatever the pose, when something else has GNSS running (Roadguard does not turn it on
itself while parked); power being connected, when the driver has power start recording; or Record
being pressed. A resume is a camera bring-up without the start-up checks — the session already
began — so a failure from there is an ordinary recovery (§3.2), not the end of the session. When
the vehicle is already moving there is no start-up countdown.

**Sleeping** ends the session the way a stop does, so the service stands down and Roadguard
holds no wake lock, sensor or receiver at all. It does *not* set the explicit-Stop latch, so
a return to the app, or power arriving while it is open, starts recording as usual, and a quiet
notification says what happened and records again with one tap. Recording cannot come back by
itself from here: once the service has gone, Android does not let an app start the camera from
the background, and keeping the service alive indefinitely would be neither "lowest power" nor
honest about what the phone is doing.

The thresholds are reasoned, not measured (`docs/testing.md` §5.6), and are gathered in
`ParkingTuning` so real traces can replace them. Diagnostics shows the live evidence — whether
motion data is arriving, the current vibration, how long the vehicle has been still, and what
last counted as movement — so they can be tuned on a real phone.

### 3.5 Location reminders: a chime when parked at a chosen place

A driver can mark places on the offline map -- home, work, the shops -- each with a radius. When
the car is **parked** at one of them, a gentle three-ding chime, like a car's seatbelt reminder,
repeats every interval (a minute by default) to remind them to switch Roadguard off. It is a
reminder, not a control: it never stops, pauses or delays anything.

**"Parked" is parking's verdict, not a second detector.** The reminder plays only while the
recorder is `RecorderStatus.Parked` (§3.4), *and* the parked position is inside an enabled place.
Driving through a place, or sitting at its lights, never plays it -- there is no parked position
until the car has parked. Nothing in the reminder measures stillness, motion or speed.

```
RecordingController.state ──── status == Parked? ─┐
LocationEngine.state ───────── fixes, filtered ────┤
ReminderLocationRepository ─── the places ─────────┼─► LocationReminderMonitor ─► LocationReminderEngine
Settings ───────────────────── on/off, interval, ──┘        (observer)               (pure: decides)
                               pause-after time                 │
                                                                ▼ chime / stop
                                                  ChimePlayer ─► one AudioTrack per sequence,
                                                                 transient duckable audio focus
```

**Where the parked car is** (`ParkedPositionEstimator`). Parking only happens once the car has
been verifiably still for the whole *pause after* time (five minutes at the least), so every fix
taken in that window is a fix of the parked car. While the car is driven the reminder remembers
recent fixes; at the moment it parks, the sharpest one taken since the still period began -- the
window is the *pause after* setting -- becomes the parked position. A fix counts only if it
reports an accuracy within parking's own 30 m limit, was live when it arrived (a cached "last
known location" is not), and does not show the car moving at parking's own 2.5 m/s. With no such
fix -- an underground car park -- there is no reminder, unless something else later produces one.

**GNSS stays released.** Parking lets the receiver go, and the reminder never asks for it back: it
uses fixes that already exist. If the app is on screen while parked the UI's own GNSS claim keeps
fixes coming, and a *strictly sharper* fix replaces the parked position; a fix that is only as
sharp never does, which is what stops a drifting receiver walking the position about.

**Matching** (`LocationReminderEngine.select`). Inside means within the radius, boundary included,
on the same great-circle distance the parking detector measures drift with. Where enabled places
overlap, the closest centre wins, then the lower id, so the answer never depends on list order.
Once a place has matched it is kept until the position is more than its radius plus a margin --
20 m, or the fix's accuracy if that is larger -- outside it. That hysteresis, and the
sharper-only rule above, are why drift across an edge cannot flicker the reminder on and off.

**Timing.** The first chime of a stop plays the moment both conditions hold, then once per
interval. The interval belongs to the parking *episode*, not the place, so one stop can never
produce overlapping or doubled chimes, whichever overlapping place is named. Silencing -- from the
driving screen, the reminder screen or the ongoing notification's *Silence reminder* action --
lasts until the episode ends; the next park, anywhere, re-arms it. The reminder stops at once
when the car moves (the recorder leaves *Parked*), when the place is disabled or deleted, when
reminders are switched off, or when the driver silences it.

**Lifecycle, and what it costs.** `RecordingService` starts the monitor when it attaches and stops
it in `onDestroy`, so the reminder lives exactly as long as a session's service does. It adds no
service, no wake lock, no sensor and no GNSS request: while parked, the service and its wake lock
are already held for parking's movement watch (§3.4), and that is what lets a chime scheduled
with the screen off play on time. When the watch period ends and Roadguard switches itself off,
the recorder goes idle, the reminder goes quiet, the service stands down as before, and the
monitor's `stop` releases the audio. The reminder never influences `ServiceStandDown`: it cannot
keep Roadguard running one second longer than parking already does. Between chimes it runs one
timer and holds nothing else.

**Audio.** The chime is synthesised (`ChimeSynth`): three soft 880 Hz dings with a gentle octave,
an 8 ms attack and an exponential decay, peaking about 10 dB below full scale, two seconds in
all. Each sequence gets its own static-mode `AudioTrack`, created when it starts and released
when it ends; a request while one plays is dropped, so sequences cannot overlap. The usage is
`USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` -- the satnav-prompt usage: it plays at the driver's media
volume, reaches the car's speakers when connected, is not muted by vibrate mode (as a
notification-stream sound would be, on the phone in a cradle that most needs it), and is not an
alarm (`USAGE_ALARM` would override Do Not Disturb and the volume). Audio focus is requested
transient and duckable, so music dips for two seconds; a refusal -- a call -- skips that
sequence, and losing focus mid-chime stops it. Android 15+ grants focus only to the top app or
one with a foreground service; a reminder only ever plays while the parked session's foreground
service is running.

**Isolation.** The monitor reads published state and plays a sound. It has no handle on the
recorder's controls, so it cannot reach recording, clip finalisation, resumption, battery-safe
mode, thermal management or storage. Its coroutines are a child job of the application scope;
a failure in them stays there.

**Storage and privacy.** Places are rows in the on-device Room database (table
`reminder_locations`, added by migration 2→3, validated on every write by
`ReminderLocationRepository`). Backup and device transfer are disabled for the whole app, nothing
is looked up -- places are picked on the offline map, never by address -- and the Diagnostics
section about reminders deliberately omits coordinates and place names.

## 4. Camera orientation — the boring, normal way

The specification is emphatic (§3): do not invent a camera-angle system. Roadguard does not.

* An `OrientationEventListener` reports device rotation; after a `SETTLE_MS = 700`
  debounce it is fed to `UseCase.snapToSurfaceRotation(degrees)` and thence to
  `setTargetRotation(...)` on both `Preview` and `VideoCapture`.
* Because the container is MPEG-4, **CameraX writes rotation as a composition-matrix hint and
  does not rotate pixels.** The encoder therefore always sees the same sensor-natural frame
  size, and no rotation ever causes a reconfiguration. `Recorder` latches the rotation at the
  start of each segment, which is exactly the segment-boundary rule above.
* Portrait phone → portrait video. Landscape phone → landscape video. That is the whole model.

## 5. Preview versus recording: a structural guarantee

Preview zoom is display-only, and this is enforced by construction rather than by care:

* `PreviewFit` returns **pure numbers** — a scale, two biases, and some reporting fields. They
  are consumed only by the composable that draws the viewfinder, as a `graphicsLayer` scale
  plus a clip.
* Roadguard **never sets a `ViewPort`** on its `UseCaseGroup`. `javap` on
  `camera-core-1.6.1.aar` confirms `ViewPort` propagates into
  `VideoCapture.setViewPortCropRect(Rect)`, which crops the recorded stream. So there is no
  `ViewPort` to leak.
* `CameraControl.setZoomRatio()` **does** change the sensor crop and therefore the recording.
  It is wired exclusively to the separate, advanced "recording zoom" setting, which defaults
  to 1.0× and warns about the reduced field of view.

`PreviewFit.Auto` fills the panel up to `AUTO_MAX_FILL_ZOOM = 1.35f` and then stops, preferring
a letterbox to discarding more than about a quarter of one dimension. When it does crop
vertically it biases the visible window `ROAD_BIAS = 0.30f` down the hidden height, because a
windscreen-mounted phone spends the top of its frame on sky.

**The fit is applied through the viewfinder's own hooks, not over the top of it.**
`PreviewFitTransform` implements both `ContentScale` and `Alignment` and is handed to
`CameraXViewfinder`. This matters because it removes a whole class of bug: the preview used to
derive the displayed source size from the *device* rotation and apply a `graphicsLayer` scale on
top, but the device rotation is not the rotation the viewfinder applies — CameraX combines the
target rotation with the camera's sensor mounting. The two were exactly inverted, which happened
to cancel in portrait and produced, in landscape, an image pushed 12 px off the top of the panel
with an 88 px black band along the bottom and about a quarter of the frame's width over-cropped.

`androidx.camera.viewfinder` gives a `ContentScale` the **already rotation-corrected** source size
— the chain, read out of the shipped `viewfinder-core` bytecode, is
`rotatedViewportFor(transformationInfo, size)` → `setTransform(...)` →
`contentScale.computeScaleFactor(rotatedSource, viewfinder)` → `alignment.align(...)`. So there is
no rotation parameter in the preview path at all, and nothing left to get backwards. Asking beat
deriving.

The main screen shows the effective preview zoom and, when Auto is cropping, says so — so the
user can see the difference between what they are watching and what is being written.

## 6. Overlays burned into the video

`overlay/VideoOverlayEffect.kt` uses `androidx.camera.effects.OverlayEffect` targeting
**`VIDEO_CAPTURE` only**, with `QUEUE_DEPTH = 0`. Targeting only video means the effect never
touches the preview stream and never forces stream sharing.

The one hard part is orientation. The overlay canvas lives in *camera buffer* coordinates and
is transformed by the same texture matrix as the camera image, so naively drawn text comes out
sideways. `OverlayRenderer.buildDisplayMatrix` builds a matrix that undoes
`frame.rotationDegrees` and `frame.isMirroring` relative to `frame.cropRect`, and the HUD is
laid out in that upright space. No sensor-angle arithmetic is involved; it is the frame's own
declared transform, inverted.

Redraw happens only when the *content* changes, so a HUD that ticks once a second costs one
`lockCanvas` per second rather than one per frame.

### Placement is computed, not assumed

`overlay/OverlayLayout.kt` decides where each label goes, and the renderer only rasterises what it
returns. Two rules, both of which exist because of a real bug:

* **Text is sized from the shorter frame dimension**, not the height. Sizing off height alone made
  a 1080x1920 portrait frame 78% larger text than the 1920x1080 landscape frame of the same
  resolution -- so the date/time stamp ran to x=912 while the speed started at x=468 and the two
  collided. Landscape happened to fit, which is why it only showed up one way round.
* **Every block is measured and then verified.** The layout checks that no two scrim rectangles
  intersect and that all of them lie inside the frame. If the check fails it retries with the speed
  moved to its own row, and only then with smaller text -- rearranging beats shrinking, because the
  speed is the value a driver takes in at a glance.

The class is pure Kotlin with an injected text-measurement interface, so the no-overlap guarantee is
unit tested across every resolution in the recording ladder, both orientations, all 63 non-empty
combinations of the six overlay fields, and two different font metrics. That is 693 checked layouts
per run rather than one eyeballed screen.

Scrim and text are both drawn short of opaque (`SCRIM_ALPHA = 64`, `TEXT_ALPHA = 224`): the overlay
is evidence *about* the footage, not a replacement for the part of the frame it sits on.

The on-screen HUD is separate: plain Compose widgets over the viewfinder. Free, and immune to
the preview/recording distinction.

### Location follows the screen, not the recording

`LocationEngine` is reference-counted by `LocationRequests`: the receiver runs while any of
`Recorder`, `Ui` or `Setup` wants it, at the **shortest** interval any of them asked for, and stops
when the last one lets go.

It used to be owned by the recorder alone, so speed and the map's own position only appeared once
you pressed record — which is not much use for deciding whether to press record. Sharing ownership
also fixes the inverse hazard: the thermal engine throttling the recorder to one fix every five
seconds must not freeze the map a driver is looking at, and now it cannot, because the UI's own
one-second claim still stands.

## 7. Thermal management

A dedicated engine, not scattered checks. `ThermalMonitor` gathers signals, `ThermalPolicy`
turns a reading into a `ThermalLevel` with hysteresis, and `ThermalPolicy.planFor` maps a level
to a complete `ThermalPlan` of ceilings.

Principles, in order:

1. **Recording is never stopped for heat.** Even at `Critical` the plan keeps recording.
2. **Spend the cheapest thing first.** Display, map and preview are shed before recording
   quality is touched — they cost real power and contribute nothing to the evidence. At
   `Elevated`, recording quality is untouched by design, and the screen is dimmed. At `High` the
   resolution is kept and frame rate, bitrate and the burned-in overlay pay instead; only
   `Critical` lowers the resolution, and it also caps clips at 60 s.
3. **Never flap.** Escalation is immediate; de-escalation needs the cooler reading to hold for
   `DEESCALATE_HOLD_MS = 90_000` and then steps down one level at a time.
4. **Act before the platform throttles.** `getThermalHeadroom()` is used as an early warning at
   0.80 even when the coarse status still says everything is fine.

Every `ThermalPlan` field is a *ceiling*, never a command: the recorder combines it with the
user's settings and the device profile and only ever reduces. Full detail in
`docs/thermal-management.md`.

## 8. Device capability, and what "Auto" means

`DeviceCapabilityProbe` reads runtime facts — `isLowRamDevice`, total RAM, the `cpufreq` clock
ceiling, Camera2 hardware level, whether a *hardware* encoder reports 1080p30, plus a short CPU
probe — and `DeviceTierScorer` turns them into `Baseline` / `Standard` / `Capable` **with the
reasons attached**, which Diagnostics shows verbatim.

No model name appears anywhere in this path. The Moto G04 is expected to land in `Baseline`
because of its RAM, core mix and clock ceiling — not because it is a Moto G04.

`RecordingProfileSelector` then answers the specification's actual question: not "the highest
thing the hardware admits to" but **the highest quality this device can sustain for hours**.
So `AUTO_CEILING` is `FHD` on every tier — `Baseline`, `Standard` and `Capable` — provided a
*hardware* encoder confirms 1080p at 30 fps; without that confirmation Auto records 720p. 1080p
is what keeps a number plate readable at a useful distance (the arithmetic is in
`docs/device-profiles.md`); 4K on a phone is a well-known thermal cliff, and a slightly
lower-quality recording that survives the drive beats a better one that stops. 4K remains
available manually, with a warning.

Selection order: requested → thermal step-down → what the camera and a hardware encoder
actually support → frame-rate caps → bitrate. The bitrate comes from the *Recording detail*
setting (`BitrateSetting`): a table for "Longest recording" and "Balanced (recommended)", the
default, which gives 1080p30 8 Mbps; "Highest detail" leaves it to the phone's own encoder
profile. The thermal plan's bitrate scale is applied after, and the result is held inside the
range the encoder reports.
Every step appends a plain-English line to `rationale`, which Diagnostics displays, so "why did
Auto pick 720p?" always has an answer on the device.

## 9. No codec setting

CameraX 1.6.x gives an application **no way to choose the video encoder**. `Recorder` derives
it from the device's own encoder profiles, and the only public override,
`Recorder.Builder.setVideoMimeType`, exists solely in the 1.7 alpha line behind
`@ExperimentalMimeTypeApi`.

Roadguard will not put an alpha camera stack in the path of the one thing it must not get
wrong, and it will not ship a setting it cannot honour. So:

* there is no codec setting;
* `RecordingProfileSelector.predictCodec` **predicts** the codec (for bitrate arithmetic and
  for display) rather than selecting it;
* the codec actually used is read back from the produced file and shown on Diagnostics.

## 10. Storage

`StorageLayout` puts everything under the app's own external files directory: no storage
permission on any supported API level, a plain `File` write path with no SAF round trips, a
`.nomedia` so thousands of loop segments stay out of the user's gallery, and — the reason it is
a `Context.getExternalFilesDirs()` entry rather than a fixed path — the ability to sit on the
Moto G04's microSD card by choosing a different volume. The trade-off (uninstalling deletes the
footage) is stated in the UI and in `docs/storage.md`.

**A finished, playable segment is never moved or renamed.** Protection is a sidecar file plus a
Room row, so there is no window in which a half-finished move loses the very footage an event was
protecting — and protection survives loss of the index. The only files ever moved are ones that
cannot be played, into quarantine. A new clip or track file never takes a name that already
exists on disk.

`StorageBudget` is pure arithmetic: a reserve of `max(1 GiB, 4% of volume)` capped at 4 GiB,
trimming at 0.97 of the effective budget down to 0.90, and `planCleanup` that deletes the oldest
unprotected clips by insertion order (row id, so a clock change cannot reorder deletion) and keeps
the newest two no matter what the budget says. See `docs/storage.md`.

`StorageReconciler` runs at start-up and handles ten documented divergence cases between the
filesystem and the index. Its bias is always to **keep footage**: unreadable or unexpected files
are quarantined, not deleted. It works in two phases. The first repairs the index and
quarantines, copies nothing, and releases the recorder when it ends; the second, in the
background, tries to rebuild a playable copy of each clip that lost its index (`Mp4Salvage`),
leaving the original in quarantine untouched. Quarantine has a lifetime: files there are deleted
14 days after they were moved in, unless they are the only copy of protected footage. Details in
`docs/storage.md`.

## 10.1 Trips and tracks

Every recording session belongs to a **trip**: `TripRepository` opens one (or continues the
previous one, when the new session starts within two minutes of its end), every clip carries its
`tripId`, the trip's end advances as clips finalise, and it is closed and named when recording
stops. `TrackRecorder` writes the trip's GPX track from the same location updates the overlay
reads. Both are guarded so a failure in either leaves recording untouched — the trip is index
rows and the track is a small side file; neither can reach the camera or the encoder.

Naming uses the offline map archive itself: `PmtilesReader` walks the PMTiles directories to
fetch the nine tiles around a coordinate, `VectorTileDecoder` reads only the `places` layer out
of them, and the pure `PlaceRanking` and `TripNaming` decide what the trip is called. Full
detail, including the verification against the published archives, in
[`docs/trips-and-tracks.md`](trips-and-tracks.md).

## 11. Events

`ImpactDetector` is a multi-stage detector, not a threshold: rolling 4-second history →
candidate window → feature extraction (peak, energy, duration above half peak, horizontal
fraction) → discrimination (vertical-dominated inputs are road surface; a moving gravity vector
before the peak means the phone was handled) → GNSS speed context → weighted confidence against
a per-sensitivity bar, plus a cooldown.

`ProtectionPlanner` maps an event timestamp plus the pre/post window onto segments by
**overlap, not containment**, so an event near a boundary protects both files; in-progress
segments are considered only up to `now`.

Detail, and an honest statement of what is and is not validated, in `docs/event-detection.md`.

## 12. Maps

MapLibre Native, rendering a bundled style from a local PMTiles archive — `pmtiles://file://…`,
a scheme proven present in the shipped `libmaplibre.so`. Glyphs and sprites are bundled as
assets under `asset://map/…`, so **nothing at runtime contacts a tile or font server**. The
style JSON carries a `__PMTILES_URI__` placeholder that `MapStyleProvider` substitutes with the
installed archive's absolute path.

The style is cut to 18 layers. Published vector styles run to 200–324; the Moto G04's Mali-G57
is an **MP1** part (a single shader core), and the whole road network is expressible as two
layers using `match` on the Protomaps Basemap `kind` attribute, so width and colour select the
road hierarchy without a layer per class. See `docs/offline-maps.md`.

## 13. UI

Compose with Material 3. `RoadguardWindowInfo` uses `currentWindowAdaptiveInfo()` and the
actual window dimensions — never a hard-coded aspect ratio — to choose the split: video above
map in portrait, video left of map in landscape, each about half the window.

No `android:screenOrientation` in the manifest. The activity applies the user's orientation
mode at runtime, and declares `configChanges` so a rotation does not blink the preview. The
recording is owned by the service and is unaffected either way.

Icons are stock Material icons, fetched verbatim from `google/material-design-icons` by
`tools/fetch_material_icons.py` and checked by `tools/check_material_icons.py`. Nothing is
invented; §41 is explicit about that. Only `material-icons-core` is a dependency —
`material-icons-extended` would add several MB.

Four themes: Light, Dark, System and OLED-black.

**Over the lock screen.** The activity shows over the lock screen, so a phone locked in its
cradle still shows, and can still stop, the recording. Without the unlock a person holding the
phone can use the driving screen (record, stop, protect), the list of recordings, the player and
About. Everything else needs the device unlock (`UnlockGate`): every other screen — Settings,
Storage, Diagnostics, Location reminders and the place editor — and, on the open screens,
deleting a clip or a trip's clips, removing protection, sharing a clip, opening or sharing a GPX
track, switching the microphone on or off and retrying the map download. Showing or hiding the
map, preview zoom, re-centring the map and silencing a reminder stay open on purpose.
`RoadguardDestination.requiresUnlock` is an exhaustive `when`, so a new screen has to take a side
before the app compiles. When the phone locks with a gated screen anywhere on the back stack, the
app returns to the driving screen on resume. See `docs/privacy.md` §5.

**The screen while recording** (`ScreenSaverPolicy`). After 30 s without a touch during a
recording the screen follows the *While recording, dim the screen* setting: keep it bright, dim
it (window brightness right down, map moved once per fix), or black it out (a black screen with
"● REC hh:mm · tap to show", the camera preview detached and the map not drawn; the line moves to
a different place each minute, and the touch that wakes the screen presses nothing else). It
never lets the screen sleep, so the phone does not lock mid-drive. Nothing is dimmed while the
recorder is not writing frames, so any failure wakes the screen, nor while a dialog is open over
the driving screen. From thermal `Elevated` up, the screen is dimmed even when the setting says
keep it bright.

## 14. What is intentionally absent

* **No cloud anything.** No upload, no backup, no accounts, no analytics, no crash reporting.
  CI fails the build if a dependency matching a list of known telemetry SDKs appears on the
  release runtime classpath.
* **No auto-start on boot** — see §3.
* **No codec setting** — see §9.
* **No HDR.** It narrows encoder support and complicates playback of evidence footage for no
  evidential gain.
* **No `ViewPort`** — see §5.
* **No background location permission.** A location-typed foreground service covers
  while-in-use access.

## 15. Where to look

| Concern | Start here |
| --- | --- |
| Recording loop and failure handling | `recording/RecordingController.kt` |
| Camera binding, orientation | `camera/CameraSession.kt`, `camera/CameraOrientationTracker.kt` |
| Preview versus recording | `camera/PreviewFit.kt` |
| Thermal ladder | `thermal/ThermalPolicy.kt` |
| Storage arithmetic | `storage/StorageBudget.kt` |
| Start-up repair | `storage/StorageReconciler.kt`, `storage/Mp4Inspector.kt` |
| Auto quality | `capability/RecordingProfile.kt`, `capability/DeviceTier.kt` |
| Event detection | `event/ImpactDetector.kt`, `event/ProtectionPlanner.kt` |
| Offline map install | `map/MapRepository.kt`, `map/MapDownloader.kt`, `map/MapInstaller.kt` |
| Trips, naming, GPX tracks | `trip/TripRepository.kt`, `trip/TripNaming.kt`, `map/PlaceRanking.kt`, `location/TrackRecorder.kt` |
| Location reminders | `reminder/LocationReminderEngine.kt`, `reminder/ParkedPosition.kt`, `reminder/LocationReminderMonitor.kt`, `reminder/ChimePlayer.kt` |
| Dependency graph | `core/RoadguardContainer.kt` |
