# Troubleshooting

Start here: **Settings → Diagnostics**. It reports what the device actually said about itself —
camera and encoder capabilities, thermal signals, storage, the active recording profile with the
full reasoning behind it, and recent recorder events. Every value carries a provenance tag:

| Tag | Meaning |
| --- | --- |
| *(none)* | read straight from an Android API |
| `[measured]` | Roadguard measured it on this device |
| `[inferred]` | derived from other values |
| `[simulated]` | produced by the thermal test harness — **not a measurement** |
| `[not reported]` | the platform did not answer |

The **Export** button writes a text report to `diagnostics/`. It is never sent anywhere; sharing
it is your action.

---

## Recording

### Recording will not start

1. **Permissions.** Camera is required. Settings → Apps → Roadguard → Permissions.
2. **Storage.** If the Storage screen shows `Critical`, free space is below the reserve
   (`max(1 GiB, 4% of the volume)`, capped at 4 GiB) or the usable loop is under 256 MB.
   Roadguard will not start recording into a volume that has no headroom — see `docs/storage.md`.
3. **Another app has the camera.** Only one app can hold it. Close any other camera app.
4. **Diagnostics → Camera.** If no camera reports supported qualities, CameraX has not
   initialised; restart the app and check for a camera-service error in the recent events list.

### Recording did not start when I opened the app

**Settings → Startup → Start recording automatically** starts a recording when Roadguard is opened,
after the configured start-up delay. If it is on and nothing happens:

1. **Camera permission.** Auto-start is skipped silently when the camera permission is not held,
   so grant it first (Settings → Apps → Roadguard → Permissions).
2. **It starts once per launch.** Auto-start fires when the app is brought to the foreground on a
   fresh launch, not every time you return from another screen.
3. **You stopped the last recording by hand.** An explicit Stop is remembered across app restarts,
   so opening the app and connecting power both stand down until you press Record once more — a
   deliberate Stop is not undone by an automatic trigger. Recording once by hand re-arms both. (A
   device shutdown or a low-battery stop is not counted as your Stop and suppresses nothing.)
4. **It cannot start while the app is in the background** — see *Recording did not start on boot*
   below for why a camera service can only be promoted from a visible screen.

### Roadguard kept recording, or stayed active, after I stopped it

Pressing **Stop** ends the recording *and* the foreground service: the notification clears, the
camera is released, and Roadguard drops out of the "active apps" list. It no longer sits in the
background holding the camera. If you ever saw it keep an "active" entry, or start recording again
on its own after a Stop — for instance when you plugged the phone in at home — that was a service
that outlived its recording. It now stands down once the session is over, and an explicit Stop
suppresses the automatic starts until you record by hand again.

Two things are deliberately *not* affected:

* **Start when power is connected** still works, but only while Roadguard is open on screen (a
  camera service can only be promoted from a visible app), and only if you have not just stopped by
  hand. Plugging into the car with the app open starts a drive; plugging in at home after a Stop
  does not.
* **A recording in progress** is never touched by any of this. The service only stands down once
  nothing is being written and the last clip has its closing index.

### Recording stops on its own

Only five things end a recording that you did not stop yourself:

| Cause | What you will see | Fix |
| --- | --- | --- |
| The battery is nearly flat (3 % or less, not charging) | a "Roadguard stopped recording" alert naming the battery level | charge the phone. The last clip was closed cleanly before the phone could die mid-write |
| The car stayed parked (Settings → Power → *Pause recording when parked*) | *Parked*, then after the watch period a silent "Recording stopped while parked" notification | nothing is wrong; tap the notification to record. See *Recording paused and the app says "Parked"* below |
| A power-disconnect behaviour | recording stopped when you unplugged | see *Recording stopped when I unplugged* below |
| Android killed the process | a "Recording was interrupted" notification | tap it to resume, then see *Recording stops when the screen turns off* below |
| The phone was switched off | nothing to fix | the clip in progress was closed during shutdown |

Everything else — the camera taken by another app, an encoder error, a full or missing memory
card, frames that stop arriving — does **not** end the recording. Roadguard shows
**Reconnecting** and keeps trying; see the next entry.

Heat is **not** on this list either. Roadguard never stops recording for thermal reasons — it
reduces quality instead.

### Recording paused and the app says "Parked"

That is **Settings → Power → Pause recording when parked**, on by default. Once the car has not
moved for ten minutes, Roadguard closes the current clip and releases the camera, GNSS and the
screen's keep-awake, and the motion sensor alone watches for the car to move off. Recording comes
back by itself, with no countdown, as soon as it does. Pressing **Record**, or connecting power
when *When power is connected* is set to start recording, resumes it at once.

If the car has not moved for a further 30 minutes, Roadguard switches off completely: the
notification is replaced by a silent "Recording stopped while parked" one, and nothing of
Roadguard runs. From then on recording does **not** come back by itself, because Android does not
let an app start the camera from the background (see *Recording did not start on boot* below).
Tap the notification, open the app, or connect power while it is open. This is not counted as
your Stop, so the usual automatic starts still apply.

Both times are adjustable in the same place, and the switch turns the whole thing off for anyone
who wants an uninterrupted recording, such as a phone on permanent power watching a parked car.

**It did not resume when I drove off.** It resumes on the phone being shaken the way a moving car
shakes it *while it still sits the way it was parked*. If you took the phone out and put it back
at a different angle, or left it lying on a seat, it will not — that is the rule that keeps it
from recording the inside of your pocket. Press Record, or connect power. GNSS speed also
resumes it, but only while something else has GNSS running (the app on screen, for instance):
Roadguard does not run GNSS itself while parked.

**It never pauses.** Diagnostics → *Parking* shows why. "Motion data: none" means the
accelerometer is not delivering, and without it Roadguard never decides the car is still. A
*Vibration* steadily above 0.10 m/s² — typically an engine left idling, or a mount that rattles —
reads as a car that could be moving, and that is deliberate: pausing a recording that should
have carried on is the worse mistake. *Last movement* names what last restarted the count: the
motion sensor, GNSS speed, or a GNSS position more than drift explains. These thresholds have not
been measured in a car yet (`docs/testing.md` §5.6); the figures Diagnostics shows are exactly
what would tune them.

### The location reminder does not sound

The reminder plays only when **both** of these hold, and Diagnostics → *Location reminders* says
which one does not:

* **Roadguard has paused recording because the car is parked.** The reminder is tied to *Pause
  recording when parked* (Settings → Power). With that off, the car is never judged parked and no
  reminder plays; with it on, the chime starts after the *Pause after* time -- ten minutes by
  default. Lower it (five minutes at the least) for the reminder to sound sooner.
* **GPS places the parked car inside an enabled place.** "No GPS fix sharp and recent enough"
  means no fix within 30 m accuracy was taken while the car stood still -- typical of an
  underground car park or a garage. A larger radius does not help with that; a fix does. If the app
  is open on screen, its own GPS claim may produce one, and the reminder starts when it does.

Also check that reminders are switched on, that the place's own switch is on, and that the media
volume is up: the chime plays at **media volume**, like a navigation prompt, so it is heard on a
phone set to vibrate but not with media muted. It is skipped while a call is in progress.

**It stopped by itself.** It stops when the car moves off, when you silence it, when the place is
switched off or deleted, and when Roadguard switches itself off after the parked watch period. It
does not keep Roadguard running to go on reminding.

**It sounds at the wrong place.** The places and their circles are on the map at the top of the
*Location reminders* screen. Where circles overlap, the one whose centre is nearest the car is
used. GPS can be tens of metres out near tall buildings; a radius of 50 m or more is the most
dependable.

### The battery went flat while recording

At 3 % (not charging) Roadguard stops recording on purpose and closes the clip in progress
cleanly, then posts a "Roadguard stopped recording" alert naming the battery level. Every clip
finished before that is on the disk and in the list. If the phone died before it reached 3 % --
some phones shut down with little warning, or the app had already been killed -- only the clip in
progress is lost: it has no index yet, and the next start-up moves it to quarantine and says so.

Nothing in the recorder deletes earlier clips because the battery ran down. What *can* make an
entire day look gone is the loop (below), or the start-up check that runs when the app is next
opened. Three weaknesses in that check are fixed; the first is rare on internal storage, the
other two are not tied to any storage type:

* **The whole index could be dropped against an empty folder.** The check compares the index
  with the recordings folder. If that folder is empty or unreadable at the moment the app starts
  — a memory card still mounting; on internal storage only if the app is opened within moments of
  unlocking, since nothing starts Roadguard at boot — every entry was removed, trips, tracks and
  protection marks with them, while the files stayed on the disk. It now refuses to judge an
  unreadable folder, and a folder holding no earlier recording keeps every entry, shown as
  *missing*, until a start-up that can tell the difference.
* **A whole file that could not be described was quarantined.** Deciding whether a clip is
  playable used to lean on the platform's metadata reader. A file with its index and its video
  intact whose metadata that reader could not return *this time* was classed as truncated and
  moved to quarantine — for an interrupted clip, and for any clip the index had lost. The
  structure of the file now decides: a whole file is left where it is and tried again next time,
  and only a file with no index, or an index cut short, is quarantined.
* **The last finished clip could be unplayable.** A finished clip is closed without being forced
  to the disk, so a phone that lost power within half a minute of a clip finishing could keep an
  entry saying "complete" for a file whose end never made it. Each clip is now flushed to the
  storage before its entry is marked complete, and the newest finished clips are checked for a
  whole index at every start-up.

A failure part-way through the check used to stop it silently, leaving Diagnostics saying it had
not run. Each step now runs on its own, so a fault in one cannot prevent the re-indexing of files
in another, and a failed pass says so in Diagnostics.

**To find out what happened to your footage**, force-close Roadguard, open it again, and read
three lines in Settings → Diagnostics:

| Reading | Meaning |
| --- | --- |
| *Recordings on disk* is 0 and *Quarantined files* is 0 | nothing from that day is on the phone any more. The loop deleted it (see below), or it was never written to this folder |
| *Recordings on disk* is larger than *Segments indexed* | clips are on the disk that the list does not know about. The start-up check re-indexes them; *Startup reconciliation → Files re-indexed from disk* says how many it just did, and a note explains any it left for next time |
| *Files on disk without an index row* is more than 1 | the exact count of clips the list cannot show, by name rather than by subtraction. One is normal while recording (the clip being written). More than one at rest means the index refused or lost those rows; the recorder retries them as later clips finish, and the next start adopts whatever is left |
| *On disk not yet indexed* is more than a clip's worth | the clip being recorded right now is bytes on the disk but zero in the index until it finishes, so a small gap here is normal *while recording*; a large gap at rest is footage the index has lost, re-indexed on the next start. This line and *Indexed clip bytes* are why the on-disk total and the storage screen's *Loop footage* can differ without either being wrong |
| *Quarantined files* is more than 1 | clips were written and then judged unplayable. Each is listed with its verdict; "truncated: N bytes of video with no index" is a clip cut off mid-write |
| *Startup reconciliation → Index rows dropped* is large | the index was emptied against an empty folder, the first fault above. The files are re-indexed on the next start if they are still there |

A quarantined clip is in `Android/data/io.github.tunlezah.roadguard/files/quarantine/` over USB,
and can usually be repaired on a computer with `untrunc` or `ffmpeg`.

Also check the loop size. Recording is a loop, not an archive: the default budget is 5 GB, which
at 1080p is typically around an hour of footage or less, so most of a full day is deleted, oldest
first, long before the battery runs down. Diagnostics → Storage → *Loop coverage* shows how much
history the loop keeps at the bitrate this phone actually produces. Raise the budget (Settings →
Storage) or protect the trips you want to keep; protected footage is never deleted by the loop.

### Recording says “Reconnecting”

Something stopped the frames and Roadguard is bringing the recorder back. It retries after 1, 2,
4, 8 and 15 seconds, then once a minute for as long as the session lasts, and resumes at once when
the camera becomes available again. If it has not recovered after 30 seconds you get a
"Recording interrupted" alert. The message on screen and in the notification says why:

| Message | Usual cause | What to do |
| --- | --- | --- |
| *Another app is using the camera* or *The camera stopped supplying frames* | a video call, the stock camera app, a QR scanner | close the other app; recording resumes by itself |
| *Storage is full* | the loop has nothing left it may delete, because protected footage fills the volume | unprotect or export protected footage |
| *The recording location cannot be written* | the memory card was removed or has not mounted | re-seat the card; recording resumes when it is writable again. Roadguard deliberately does **not** fail over to internal storage — that would scatter one drive's footage across two devices |
| *The camera refused the preferred settings; recording at …* | the camera would not run the chosen resolution, frame rate or effect | nothing: Roadguard is already recording at a safe fallback. Choose a lower setting to make it stick |
| *The video encoder failed* or *The camera could not be configured* | a device or camera-service fault, usually transient | nothing, unless it persists; then restart the phone |

To save battery, Roadguard keeps the phone awake for only the first five minutes of reconnecting.
After that it still retries, but only while the phone is awake for some other reason — turning
the screen on is enough. Press **Stop** if you do not want it to keep trying.

### The Stop button is stuck on “Stopping”

Pressing Stop shows **Stopping** while the current clip is finalised, then returns to **Not
recording**. If it ever appeared to hang on *Stopping* forever, that was a state-machine defect:
the finished clip was already saved, but the recorder was parked in the transient *Stopping*
state and the chip and notification never cleared. It is fixed — a normal stop now settles on
*Not recording*.

The reason it mattered beyond cosmetics: a user who believes Stop did not work is likely to
force-stop the app, and force-stopping mid-clip is exactly what truncates the current segment
(see the next entry). A Stop that visibly completes avoids that.

### I recorded, but the files are not there

First, where the files are: Roadguard writes to its own app storage,
`Android/data/io.github.tunlezah.roadguard/files/recordings/` (`…roadguard.debug/…` for a debug
build). A `.nomedia` marker keeps thousands of clips out of the Photos/Gallery app, and on
Android 11+ many third-party file managers cannot browse `Android/data/` at all. **Browse the
recordings inside Roadguard** (the Recordings screen), over USB/MTP from a computer, or through
the app's Share action — not the phone's gallery.

If the in-app Recordings list itself is empty or missing a drive:

| What happened | Why | What you see |
| --- | --- | --- |
| The app was killed mid-clip | battery optimisation, a vendor "app sleep" list, swiping the app away on some launchers, or a power cut at ignition-off. An MP4 only becomes playable when its index is written **at the end** of the clip, so a clip cut off in the middle has no index | the interrupted clip is moved to `quarantine/` on the next start — the quarantine count in **Diagnostics → storage** rises — rather than shown as a normal recording. A drive shorter than one segment (default 3 min) that ends in a kill can leave *nothing* in the list |
| The recordings folder was not ready when the app started | a memory card still mounting after a reboot; on internal storage, only the app being opened within moments of unlocking | the start-up check used to drop every index entry, hiding footage that was still on the disk. It now keeps the entries (shown as *missing*) and re-checks at the next start; force-closing and reopening the app re-indexes anything that was lost this way |
| A whole clip's metadata could not be read at start-up | the platform's metadata reader failing for a moment, or for that file every time | the start-up check used to quarantine the clip as truncated, and later left it unindexed "for the next start" on every start. The duration is now read from the file's own index when the platform cannot supply it, so such a clip is adopted; only a file whose header states no duration either is left for next time |
| The database refused a clip's row | storage pressure or a database fault while recording | the clip is kept on the disk and counted in *Recording → Session*, but has no row, so the list cannot show it. The recorder used to try the row only at the clip's start and end; it now retries each time a later clip is indexed, and the next start adopts anything still missing. *Files on disk without an index row* in Diagnostics counts them |
| The battery went flat | see *The battery went flat while recording* above | at most the clip in progress is lost, and it is quarantined rather than deleted |
| The encoder failed repeatedly | a device whose hardware encoder rejects the stream | each failed clip is quarantined and the reason is in the recent events list |
| A clip's trip grouping was lost | the trip a clip belonged to was removed while the clip remained — for example after the app was force-killed mid-drive — leaving the clip pointing at a drive that no longer exists | the clip is on disk **and** in the index, but the recordings list groups by drive and used to drop a clip whose drive had gone. So the list could be **empty while _Recordings on disk_ and _Segments indexed_ were both non-zero**. Fixed: such a clip is now shown under a *"Clips not yet in a trip"* card, and the next start regroups it into a real drive |
| A microSD card was chosen and is not mounted | the card was ejected or slow to mount | Roadguard stands down rather than dropping the index or scattering footage onto internal storage; re-seat the card |

Why a *long* drive can also lose everything: once the app is killed, recording cannot resume on
its own. A camera service can only be started from a visible screen (the same reason there is no
boot auto-start). What Roadguard does instead is post a **"Recording was interrupted — tap to
resume"** notification as soon as Android restarts its service; one tap reopens the app and
starts recording again. If the kill lands in the first few minutes, before the first segment
finalises, and nobody taps the notification, a 30-minute drive can still end with a single
quarantined clip and nothing in the list. A vendor battery manager that *force-stops* the app
cancels Android's service restart as well, so after that kind of kill there is no notification at
all — one more reason to set Roadguard's battery use to **Unrestricted**.

**To tell which of these is happening, open Settings → Diagnostics** and read three things:

* **Recordings folder** and **Recordings on disk** — the exact path clips are written to, and how
  many `.mp4` files and how many bytes are actually there. If this is non-zero but the in-app
  list is short, the files exist and the index lost them; if it is zero, nothing was written to
  that folder.
* **Segments indexed** — the database's count. A gap between this and *Recordings on disk* points
  at the index, not the recorder. If instead this **matches** *Recordings on disk* and both are
  non-zero while the in-app list is empty, the footage is safe and it is the list that is at fault
  — see the *trip grouping was lost* row above, and check *Clips recovered from a missing trip*
  under Startup reconciliation.
* **Startup reconciliation** — what the last start repaired, dropped or quarantined, and the
  per-clip verdict for each quarantined file. A verdict of *truncated: N bytes of video with no
  index* means that clip was being written normally and the app was killed mid-clip. An empty
  recordings folder with nothing quarantined and nothing dropped means recording never wrote
  anything — a different fault entirely (it never started, or wrote to another volume).

Export that report (the **Export** button) after a drive that lost footage; it is the fastest
way to say which fault you are looking at.

**The single most effective fix** for the first row — by far the most common — is to stop the
platform killing the app: Settings → Apps → Roadguard → Battery → **Unrestricted**, and remove
Roadguard from every vendor "deep sleep"/"app sleep" list. See *Recording stops when the screen
turns off* below; the same platform behaviour is behind both symptoms. Shorter segments (Settings
→ Recording) also shrink how much a single interruption can cost, because only the clip in
progress is ever at risk.

A quarantined clip is **not** deleted — the video data is usually all there, just without its
index. It can be recovered on a computer with a tool such as `untrunc` or `ffmpeg`. Roadguard
deliberately does not attempt that repair itself; doing it inside the recorder that is about to
record again would be riskier than keeping the file intact and saying so.

### Recording stops when the screen turns off

Roadguard is designed to keep recording with the screen off, and holds a partial wake lock from
the start of a recording until its last clip is closed. If it stops anyway, the platform is
killing the process — you will see the "Recording was interrupted" notification:

1. **Battery optimisation.** Settings → Apps → Roadguard → Battery → **Unrestricted**. This is
   the single most common cause on Motorola, Xiaomi, Samsung and Oppo devices. Roadguard
   deliberately does not request `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` — it explains where the
   switch is instead.
2. **Vendor "app sleep" / "deep sleep" lists.** Motorola, Samsung and Xiaomi all keep separate
   lists from Android's own. Remove Roadguard from all of them.
3. **Do not swipe the app away from Recents while recording.** The service is
   `stopWithTask="false"`, so it survives — but some vendor launchers kill the process anyway.
   Use the Home button.
4. Confirm the recording notification is still present. No notification means the foreground
   service is gone, which is a platform kill, not an app bug.

### Recording did not start on boot

It cannot, and that is a platform restriction rather than a missing feature. On targetSdk 35+ a
camera foreground service can only be promoted from a **visible Activity**; the camera grant is
latched at that moment. So "auto-start" means "start when you open the app", plus "start when
power is connected **while the app is open**".

Any dashcam app claiming true boot auto-start on a modern Android version is either using an
older targetSdk or not doing what it says.

### Quality is lower than expected

**Diagnostics → Recording profile → rationale** gives the whole chain in plain English: the
device tier and every reason for it, what Auto chose, whether thermal stepped it down, whether
the camera or encoder could not do what was asked, and any frame-rate cap.

Common answers:

* **Auto tops out at 1080p on every tier**, and at 720p on `Baseline`. This is deliberate:
  sustainable quality, not peak quality. Select a resolution manually to override it.
* **Thermal step-down.** `High` steps down one rung and caps 30 fps; `Critical` steps down two
  and caps 24 fps.
* **The camera or encoder said no.** The rationale names which.

### The video is sideways, or the wrong shape

Roadguard records the way the phone is held: portrait phone → portrait video, landscape phone →
landscape video, exactly like the stock camera app. There is no angle setting, by design.

* Rotation changes are debounced for 700 ms, so a wobble on a bumpy road does not flip the
  output.
* The rotation is latched at the **start of each segment**. Rotating the phone mid-segment
  applies from the next segment; that is CameraX's contract and it is why rotating never
  interrupts a recording.
* If the *preview* looks cropped but the *file* does not, that is correct — see the next entry.

### The preview looks cropped or zoomed

That is preview zoom, and it is display-only. The video panel is about half the window, so its
aspect ratio rarely matches the camera's; Auto scales the image to fill the panel up to 1.35×
and then stops rather than discarding more of the road scene, biasing what it keeps slightly
downward (a windscreen mount wastes the top of the frame on sky).

**None of it reaches the recording.** If you want the recorded frame narrowed, that is the
separate *recording* zoom under advanced settings, which defaults to 1.0× and warns you.

### There is a gap between segments

There is, and it is small but not zero. Rolling over requires stopping the video encoder and
starting a new file that begins with a fresh keyframe. Roadguard uses the minimum-gap path
CameraX offers (`stop()` then an immediate `start()`, which the `Recorder` queues until the
previous file is closed), but the gap is a property of the encoder, not of the app.

**The gap has no recorded measurement.** No timing of it on a phone has been written down. See `docs/testing.md`.

---

## Storage

### The loop is smaller than 5 GB

The Storage screen will say "limited by available space". The effective budget is
`min(your setting, loopUsed + free − reserve)`. Free space or export footage to get the full
budget.

### Protected footage is filling the volume

Protected files are never deleted by the loop — that is the point of them. Above 2 GB Roadguard
warns you; it will not resolve it for you, because that is your evidence. Gallery → select →
unprotect, or export and delete.

### A file will not play

The player says why. Before it opens a clip it checks the file, off the main thread, and reports
one of: the file is missing; the clip is still being recorded (it can be played once it is
finished); or the file is structurally incomplete, with the inspector's verdict. If playback then
fails part-way, the message names the cause -- the file could not be read, the file is damaged, or
this phone could not decode it -- and offers *Try again*. Leaving the screen, or the app, releases
the decoder so it can never compete with the recorder; coming back resumes where you were.

If the file is in `quarantine/`, the MP4 inspector found it structurally incomplete — almost
always `TruncatedNoIndex`, meaning the video data is probably all there but the muxer never wrote
the `moov` index, so no ordinary player will open it.

Roadguard **keeps** such files rather than deleting them, and does not attempt repair. Recovery
is possible with `untrunc` or with `ffmpeg`'s error-resilient demuxers on a desktop. The cause
is nearly always power loss or a process kill mid-write.

### Footage disappeared after an update or reinstall

Recordings live in app-specific external storage, so **uninstalling deletes them**. An in-place
update does not. Export anything you need to keep.

### How do I use the microSD card?

Settings → Storage → Volume. Roadguard lists what
`Context.getExternalFilesDirs()` reports; a card must be mounted as portable storage to appear.
Recordings already written stay where they are — Roadguard never moves video files.

---

## Map

### The map says the offline map is not installed

Installation needs a connection **once**. Settings → Map → Install. After that the map works
with no SIM, no mobile data and no Wi-Fi, forever.

| Message | Meaning |
| --- | --- |
| "needs an internet connection the first time" | connect and retry |
| "not available at the moment" | that region's file could not be fetched. Try another region; retrying the same one may not help |
| "not enough free space" | the archive is about 1.1 GB, and Roadguard checks the recorder's reserve first |
| "download could not be completed" | resumable; retry |
| "data was incomplete or corrupt" | the partial is discarded and re-downloaded |

Recording is unaffected by all of these. The recorder has no dependency on the map.

### Which map is shown

Several regions can be installed at once (Storage → Offline maps). Roadguard shows the most
detailed one whose coverage contains your position, and All of Australia elsewhere; a state map
takes over once you are a few kilometres inside its coverage and hands back the moment you leave
it. Coverage is the archive's own bounding box, so right at a state border the street-level map
may show little until you are properly across. Diagnostics → Offline map lists the installed
regions and the one in use.

### The map is frozen or gone

Deliberate, at thermal level `High` and `Critical`: the map is taken off screen, which frees its
GPU work entirely, and a placeholder says it is paused for heat. It comes back on its own once
the device cools, after the 90-second de-escalation hold. Diagnostics shows the current level and
its source.

At `Elevated`, and whenever battery-safe mode is on, the map stays but stops animating: it moves
once per position fix and renders at most five frames a second.

### The map is stuttering

Expected behaviour on a single-shader-core GPU under load, and the reason the style is cut to 18
layers. If it is bad enough to bother you, turn the map off (Settings → Preview) — the video
panel expands and the encoder gets the bandwidth back.

---

## Location and speed

### No speed shown

* Location permission not granted, or GPS disabled.
* No fix yet. A cold fix can take a minute or more, and longer with no network to supply A-GNSS
  data — which is the normal offline case.
* Windscreen coatings, especially athermal or heated glass, attenuate GNSS badly. Try a
  different mount position.
* Diagnostics → Location shows fix state, satellite count and accuracy.

### Speed jumps around

`SpeedFilter` discards implausible jumps and low-accuracy fixes. If it is still noisy, the fix
itself is poor — check the accuracy figure in Diagnostics.

### The recordings list or the player shows no route (a blank thumbnail)

The little map beside a trip — in the Recordings list and on the player's *This trip* card — is
drawn from that trip's **GPX track**, not from the offline map. A blank thumbnail (the plain route
icon) means one of two things: the route is still being drawn, or there is no track to draw.

**If it fills in after a moment, that was loading, and it is now fast.** Each track is read off the
disk and turned into the thumbnail in the background. Two things used to make that slow on a modest
phone like the Moto G04, and both are fixed:

* the reader loaded the *whole* GPX file into memory and scanned all of it, for every trip, before
  the first thumbnail appeared. It now streams the file a line at a time and keeps only the
  coordinates, so a long drive's track costs a fraction of the memory and time; and
* the list revealed *all* the thumbnails only after the *last* track had been read. It now reveals
  them in waves as they are read, and the **player reads only its own trip's track**, straight
  away, instead of waiting for the whole list — so opening a clip shows its route promptly.

**If it stays blank, the trip has no usable track.** A track needs location fixes, and there are
several reasons a drive may have recorded none — most of them phone settings, not the app:

| Check | Where | Why it matters |
| --- | --- | --- |
| **Location permission** | Settings → Apps → Roadguard → Permissions → Location: **Allow all the time** or **while using**, and **Use precise location ON** | With permission denied there are no fixes at all. With only *approximate* location, fixes are too coarse to accept, so the track stays empty and no route is drawn |
| **Location master switch** | Settings → Location → **On** | Off means no provider, no fixes, no track |
| **Google Location Accuracy** | Settings → Location → Location services → **Google Location Accuracy: On** | The Moto G04 is a single-band GNSS device; with this off, and under trees or between buildings, the first fix can take long enough that a short drive ends before any point is recorded |
| **Save a GPX track of each trip** | Roadguard → Settings → Location | If this is off, or *Use location* above it is off, no track file is written and there is nothing to draw |
| **A very short drive** | — | A drive that moves less than about five metres, or ends within a fix or two of starting, has too few points for a shape. `TrackPointFilter` deliberately ignores tiny movements and poor fixes |
| **microSD removed or swapped** | — | Tracks live in Roadguard's storage. If they were on a card that is now out, the file cannot be found and the thumbnail is blank until the card is back; re-seating it brings the routes back on the next list rebuild |
| **Battery optimisation killed the drive early** | Settings → Apps → Roadguard → Battery → **Unrestricted**, and remove it from Motorola's own "app sleep" list | A drive cut short still has a route, just a shorter one; but a drive killed in its first seconds may have no points yet |

To tell "no track" from "still loading", open **Settings → Diagnostics → Location** while driving:
a *Fix quality* of *Good* and a rising satellite count mean fixes are arriving and a track is being
written. If the fix never leaves *Searching*, the causes above are where to look.

The offline map being installed or not makes **no** difference to the route thumbnail — it only
affects the trip's **name** ("Harrison → Braddon"). A trip can have a perfectly good route and still
be named by its time if no map is installed.

---

## Events

### Nothing is detected

1. Check event detection is enabled (Settings → Events).
2. **Look at the near-misses in Diagnostics.** Rejected candidates are listed with their
   features, confidence and the reason for rejection — "vertical-dominated: looks like road
   surface", "too brief", "vehicle stationary", "phone appears to have been handled". That tells
   you which stage is rejecting, which is far more useful than guessing.
3. Raise sensitivity to High (1.8 g peak threshold, 0.40 confidence bar).
4. A loose cradle absorbs impacts. A firm mount is worth more than any setting.

### Too many false events

Lower sensitivity to Low (3.5 g, 0.62 bar). If speed bumps are still triggering, the near-miss
list will show a high vertical fraction — which is the case `minHorizontalFraction` exists to
reject, and it means the cradle is transmitting a lot of vertical energy. Check the mount.

### An event protected less footage than expected

`Incomplete` means the post-roll never finished — usually a process kill or a power loss right
after the impact. Roadguard closes the event with whatever footage exists and marks it honestly
rather than claiming a full window.

Note also that Roadguard is **not** a certified crash detector: it will miss some collisions and
protect some non-collisions. See `docs/event-detection.md` §8.

---

## Battery, heat and power

### The phone gets hot

Expected — see `docs/thermal-management.md`. Roadguard reduces work in four steps and never
stops recording for heat.

Practical mitigations: shade the phone, do not leave it in direct sun on the dash, mount it in
airflow from a vent, turn the map off, turn the screen off (dimming is on by default), and
prefer a lower resolution over 4K.

### High battery drain

Continuous video encoding plus a GPU-rendered map plus GNSS plus a lit display is close to the
worst case for a phone. Roadguard is designed to run on a charger.

On battery, **battery-safe mode** takes over when the phone's Battery Saver is on, when the
battery reaches the threshold in Settings → Power (15 % by default), or as soon as you unplug if
"On power disconnected" is set to the battery-safe profile. It never applies while charging. In
battery-safe mode Roadguard:

* lets the screen turn off instead of keeping it awake;
* stops animating the map;
* records at no more than 720p and 30 fps, without stabilisation, night assist or a second
  camera — applied at the next clip boundary, so no clip is cut short;
* takes a GPS fix every two seconds instead of every second.

The timestamp and speed overlay and the bitrate are left alone. A flickering car charger does
not make it flap: a change applies only once it has held for a minute.

What costs the most, in order, if you want to go further by hand: the screen (Settings → Preview
and display → *Keep the screen on*), the map (the *Hide the map* button on the driving screen),
resolution above 1080p, 60 fps, and stabilisation.

### Recording stopped when I unplugged

Check Settings → Power → "On power disconnected". The default is **keep recording** — a loose
cable must not end a recording — but "stop", "stop after a delay" and "battery-safe profile" are
all available and one of them may be selected.

---

## Build and install

Covered in `docs/build.md`. The two things that bite most often:

* **`INSTALL_FAILED_UPDATE_INCOMPATIBLE`** — you have a build signed with a different key.
  `adb uninstall io.github.tunlezah.roadguard` first (this deletes the footage).
* **Bogus "unresolved reference" errors in files you did not touch** — two concurrent Gradle
  builds corrupted Kotlin's incremental cache. `rm -rf app/build/kotlin`, then use
  `tools/gradle-serial.sh`.

---

## Reporting a problem

Include:

1. The **Diagnostics export** (Settings → Diagnostics → Export). It carries the device, the
   capabilities, the active profile with its reasoning, and recent recorder events.
2. What you expected and what happened.
3. Whether the phone was hot, on a charger, and screen-on or screen-off.

Roadguard has no crash reporting and no telemetry, so a report is the only way anything reaches
a developer. That is the trade-off for `docs/privacy.md`.
