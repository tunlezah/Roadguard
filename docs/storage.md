# Storage

A dashcam writes continuously for hours and must never fill the phone. Roadguard's storage
design has three jobs, in this order: **do not lose footage**, **do not fill the device**, and
**survive being killed at the worst possible moment**.

---

## 1. Where files live

Everything sits under the app's own external files directory —
`Android/data/io.github.tunlezah.roadguard/files/…` — reached through
`Context.getExternalFilesDirs()`.

| Directory | Contents |
| --- | --- |
| `recordings/` | loop segments (`.mp4`) and protection sidecars (`.protected.json`) |
| `quarantine/` | files the inspector could not verify — kept for 14 days, longer if they are the only copy of protected footage (§6) |
| `tracks/` | one GPX track per trip, while the GPX switch is on (the default); deleted with the trip's last clip — see [`trips-and-tracks.md`](trips-and-tracks.md) |
| `diagnostics/` | exported diagnostics reports |
| `maps/` | the installed offline map archive |
| `.nomedia` | keeps thousands of loop segments out of the user's gallery |

Why this location and not `MediaStore` or a user-chosen SAF tree:

* **no storage permission** is needed, on any supported API level;
* the recorder's write path is a plain `File`, with no SAF round trips — on a low-end device
  those round trips are a real cost on a hot path;
* it can be placed on a **removable volume** just by choosing a different
  `getExternalFilesDirs()` entry, which is how the Moto G04's microSD slot is used;
* thousands of three-minute clips do not pollute the user's photo gallery, while remaining
  reachable over USB/MTP and shareable through the app's `FileProvider`.

The trade-off is real and is stated in the app as well as here: **uninstalling Roadguard
deletes the footage.** Export anything you want to keep first.

## 2. The reserve — how Roadguard avoids filling the phone

Two hard facts set the floor:

* CameraX's `Recorder` **aborts a recording with `ERROR_INSUFFICIENT_STORAGE` once free space
  falls below 50 MiB** (`docs/research/camera-pipeline.md` §13). Anything near that number is
  already too late.
* Android's own low-storage warning fires in the same neighbourhood as a few percent of the
  volume, and a device in that state misbehaves in ways that have nothing to do with Roadguard.

So the reserve — space Roadguard will never spend, whatever the user's settings say — is:

```
reserve = clamp(4% of volume, min = 1 GiB, max = 4 GiB)
```

The cap exists so a 512 GB card does not lose 20 GB to headroom. The floor exists because 4% of
a 16 GB phone is 640 MB, which is not enough room for Android, the map archive and the app's own
database.

## 3. The budget

`StorageBudget.evaluate` computes, from the user's requested loop size (default **5 GB**):

```
ceiling          = loopUsed + free − reserve
effectiveBudget  = min(requested, ceiling)
trimTrigger      = 0.97 × effectiveBudget
trimTarget       = 0.90 × effectiveBudget
```

* Protected footage and map data are excluded automatically: they are not free space, so they
  never appear in `ceiling`.
* `budgetLimitedByDevice` is set when the device has less room than the user asked for, and the
  Storage screen says so rather than silently under-delivering.
* The 0.97 → 0.90 gap means trimming runs **in batches** rather than deleting one file every
  segment. Continuous small deletes on low-end eMMC are exactly the kind of write amplification
  worth avoiding.

State is `Ok`, `Warning` (budget limited by the device, or free space under twice the reserve)
or `Critical` (free space under the reserve, or an effective budget under
`MIN_VIABLE_LOOP_BYTES = 256 MiB`). `Critical` means recording will not start.

Where a recording rate has been measured, the assessment also reports **how many hours of
history the loop holds** and **how long until deletion begins** — both tagged `[measured]` or
`[inferred]` in Diagnostics, never presented as a specification.

## 4. What gets deleted, and what never does

`StorageBudget.planCleanup` takes unprotected, **complete** segments oldest first and deletes
until `bytesToFree` is satisfied. "Oldest" means first recorded, in the order the index inserted
the rows (row id), not by start time: a start time is the phone's wall clock, which can jump
backwards, and sorting by it could put the clip recorded a minute ago first in the queue. The
guards:

* **Protected segments are not candidates.** Ever. Loop pressure never deletes footage attached
  to an event or marked by the user.
* **`keepNewest = 2`.** The two most recent unprotected segments are never deleted, no matter
  what the arithmetic says. A pathological budget cannot delete the footage recorded seconds
  ago — which, in a crash, is the only footage that matters.
* **A sidecar outranks the index.** Before deleting a clip, cleanup checks for its
  `.protected.json` sidecar. If one exists the clip is protected whatever its row says: the row
  is re-protected and the file kept. That closes the second crash window in §5 for the loop as
  well as for the reconciler.

Finalising a clip updates only its duration, size, end position and completion flag. It used to
write back a whole copy of the row read before the clip closed, which could silently undo a
protection applied to that clip moments earlier — an impact near the end of a segment — and
leave the footage for the loop to delete.

When deleting unprotected clips cannot free enough for recording to go on — free space would
still be under the reserve, or the loop could never reach its viable minimum — unreadable files in
quarantine are deleted next, oldest first, before recording is refused. Only if the whole quarantine would cover the shortfall: otherwise recording is refused
anyway, and deleting them would have bought nothing. Quarantined files that are the only copy of
protected footage are never part of that trim (§6). The Storage screen says what a clean-up did:
"Freed X by deleting N old clip(s)", with "and M unreadable file(s) from quarantine" when
quarantine was trimmed too.

When protected footage alone exceeds `protectedWarningBytes` (default 2 GB), the user is warned
that protected files are consuming the volume. Roadguard does not resolve that for them: it is
their evidence, and deleting it is their decision.

## 5. Protection is never a move

**No playable video file is ever renamed or moved after it is written** (the only files ever
moved are ones that cannot be played, into quarantine — §6). Protected footage stays in
`recordings/`, marked in two independent places:

1. a sidecar file, `<name>.mp4.protected.json`, and
2. a row in the Room index.

The sidecar is written **after** the video file is closed and **before** the index is updated.
The failure windows this produces are all benign:

| Crash point | Result | Recovery |
| --- | --- | --- |
| Before the sidecar | protected file with no marks | the event row is still there; reconciler closes it with whatever exists |
| After the sidecar, before the index | file marked, index unaware | reconciler re-applies protection from the sidecar |
| After both | consistent | nothing to do |

There is deliberately **no window in which a half-completed move loses the footage an event was
trying to protect** — which is the failure mode of every "move protected files to a safe folder"
design. It also means protection survives total loss of the database.

## 6. Start-up reconciliation

Roadguard assumes the last run ended badly, because sooner or later it did.
`StorageReconciler` runs once at start-up and handles eleven defined situations — ten it repairs,
and one it deliberately leaves alone:

| Situation | Cause | Repair |
| --- | --- | --- |
| Row marked incomplete | killed mid-recording | inspect the file; index it if playable, quarantine it if not, and try to salvage what was quarantined (§6.1) |
| Newest finished clip with no index, or an index cut short | power lost before the file reached the disk | quarantine it, and try to salvage it (§6.1) |
| File whose index and media are whole but whose metadata cannot be read | the platform's metadata reader failing for a moment | leave it exactly where it is; check it again next start |
| Row with no file | user deleted it, or the card was swapped | drop the row — only while other recordings are present |
| File with no row | crash between muxer finalise and index insert | inspect and adopt it; quarantine it if it has no index, and try to salvage it (§6.1) |
| File with a protection sidecar but an unprotected row | crash between marking and indexing | re-apply protection |
| Event stuck awaiting post-roll | killed just after an impact | close it with whatever footage exists |
| Clip with no trip | recorded before trips existed, or adopted above | group by the 2-minute gap rule and assign |
| Trip left recording | killed mid-drive | close it; its end is the last clip that finalised |
| Trip with no clips | its footage left the loop while the app was not running | drop the row and its GPX track |
| GPX file with no trip | leftover of a dropped trip | delete it |

**The bias throughout is to keep footage.** A file that cannot be verified is moved to
`quarantine/` and reported, not deleted at start-up. The truncated segment may be exactly the one
the user needs. Roadguard tries to rebuild a playable copy (§6.1), and the original stays in
quarantine, untouched, for a person with a repair tool. Quarantine has a lifetime (§6.2).

**Protection follows a clip into quarantine.** A clip that is protected, or that overlaps an
impact the last run was still collecting post-roll for, gets its protection sidecar before its
file is moved or its row dropped: the clip being written when the phone lost power is often the
post-roll of the impact that mattered.

**The index is never emptied on the strength of an empty folder.** Every repair compares the index
with a directory listing, and that listing is only meaningful when the folder is the one the rows
were written into and it is readable. A card still mounting after boot, shared storage not yet
served after unlock, or a volume switched in Settings all produce an empty listing, and the pass
used to drop every row on it — and with the rows the trips, the tracks and the protection marks —
for footage that was on the disk the whole time. A folder that cannot be listed now stops the
pass; a folder holding no earlier recording keeps every row whose file is missing, shown as
missing in the list and counted in the report, until a start-up that can tell the difference.

**A file's structure decides its fate, not a metadata read.** `Mp4Inspector` walks the top-level
boxes itself and asks the platform's `MediaMetadataRetriever` only for the duration and
dimensions of a file that is already whole. When that reader returns nothing, the inspector reads
the duration the file's own index declares (the `mvhd` movie header inside `moov`, a few seeks)
and the file is `Playable` on that basis, with the fields only the platform could supply left
zero. A platform reader that fails on the *same* file every time — it happens — would otherwise
keep a file out of the index on every start. Only a whole file whose header states no duration
either is reported as `IndexedButUnread`, which no caller treats as a reason to move or drop
anything: the reconciler leaves it in place for the next start, the recorder keeps it, and the
player tries it. An index box whose declared size runs past the end of the file — the power
going during the last write — is not an index at all, and the file is quarantined as truncated.

**A row the database refuses is tried again within the session.** The recorder inserts a clip's
row when the clip starts and, if that failed, again when it finalises. A clip refused both times
is kept on the disk and remembered; each later clip that *is* indexed successfully is the proof
the database is answering again, and the remembered clips get their rows then. Only a clip the
database never accepts for the rest of the session is left to start-up reconciliation.

**Each step of the pass runs on its own.** A database or file error in one step is noted in the
report and the remaining steps still run, so nothing can stand between a file the index has lost
and its re-indexing. A pass that fails outright is shown as such in Diagnostics rather than as
"not run yet".

**A finished clip is on the medium before its row says so.** The muxer closes a clip without
syncing it, so its last seconds — and the index at its very end — can sit in the kernel's write
cache for up to half a minute. A phone that loses power in that window used to be left with a row
saying "complete" for a file that was not. The recorder now flushes each clip to the storage
before marking its row, and the reconciler checks the newest finished clips for an index at every
start, quarantining one that has none. Only the structure is read for that check, so a passing
metadata failure cannot send a good clip to quarantine.

`ReconcileReport` is surfaced in Diagnostics, so a user who lost power mid-drive can see
precisely what was repaired.

Reconciliation only ever judges what an *earlier* run left behind. The recorder waits for phase
one (§6.1) — at most ten seconds — before writing anything, and files this process created are
skipped regardless: an in-progress MP4 has no index yet, so it looks exactly like a truncated one
and would otherwise be quarantined out from under the recorder.

### 6.1 Salvage: rebuilding a clip that lost its index

A clip being written when the app was killed, crashed in native code or lost power holds all of
its video and none of the index a player needs (§7). It is still moved to quarantine at the next
start. Roadguard then tries to **rebuild a playable copy** in `recordings/` under the clip's
original name (`Mp4Salvage`). The original in quarantine is never modified.

**Two phases**, so the first recording after a crash is not held up by copying whole files:

1. `StorageReconciler.reconcile` repairs the index and quarantines, and copies nothing. A clip
   waiting to be rebuilt keeps its row, marked unfinished, with its trip, its events and its
   protection. The recorder's start gate is released when this phase ends.
2. `StorageReconciler.salvagePending` then runs in the background and does the rebuilding.

While a rebuild is pending, the list of recordings shows that clip as "The file is missing. It may
have been removed or quarantined."; when the rebuild succeeds the same entry becomes playable,
marked recovered, and Diagnostics' start-up note for the file stops ending "salvage pending". If
the process dies between the phases, the original is still in quarantine and the row is dropped at
the next start as a missing file. A salvage is deliberately not retried from quarantine on a later
start: one that crashed the process in native code would then crash every start.

Because the rebuilding runs beside a live recorder and an open gallery, it writes back only what
it determined — whole, the new length and size, the recovered mark — so a protection applied
while a clip was being rebuilt is kept. A clip deleted while it was being rebuilt stays deleted:
its copy is removed. And the copy is never moved onto a file that took its name in the meantime.

**How.** Salvage walks the media data as length-prefixed NAL units, groups them into frames and
finds the key frames. The decoder configuration comes from parameter sets in the media itself
(H.264 only) or, failing that and always for HEVC, from a complete clip recorded with the same
codec and frame size (a "donor"). The new file is written under a temporary name, checked with
`Mp4Inspector` (it must be playable, the right size and a plausible length) and, when the
configuration was borrowed from a donor, must also decode a frame; only then is it renamed into
place. Timing is rebuilt at a constant frame rate — the one the clip's index row records, or for
a file with no row that of the clip recorded nearest it — so it is approximate;
the frames themselves and their order are exact. The last incomplete frame is dropped.

The rebuilt clip keeps its row (trip, events, protection), and its profile label gains
" (recovered)"; a file that had no row is indexed as "unknown (recovered)". The player marks it:
"Recovered: this clip was cut off before it was finished, and Roadguard rebuilt it. Its timing is
approximate."

**Refused**, leaving the clip in quarantine with the reason in the start-up notes: a clip with an
audio track (the microphone was on); B-frames or reordered pictures; a codec other than H.264 or
HEVC; HEVC with no donor; no parameter sets and no donor; under one second of video; a first frame
that is not a key frame; anything that does not parse; free space below the clip's size plus
1 GiB. At most three clips are salvaged per start.

**What has been checked.** Salvage has been run end to end in the build container on clips made
with `ffmpeg` (H.264 by libx264, HEVC by libx265), cut before or inside their index: the frames
decode, to pictures identical to the originals. It has **not** been checked against a file
truncated by a phone's own muxer — there is no recorded test of that.

### 6.2 How long quarantine keeps a file

Quarantine used to keep files for ever, which on a phone that is often killed slowly turned into
gigabytes the loop could never reclaim. Now:

* a file is deleted **14 days** after it was moved in, checked at most every six hours. Its age is
  counted from the move; where the file system refuses to restamp the file, a small marker file
  `<name>.quarantined-at` beside it carries the time;
* under storage pressure, quarantine is trimmed after the loop has given up all it can (§4);
* a quarantined clip whose protection sidecar exists — including one quarantined under a
  suffixed name such as `X.1.mp4` — is exempt from both, **unless** a rebuilt copy of it stands in
  `recordings/`: that copy carries the protection, and the damaged original then follows the
  ordinary lifetime;
* the Storage screen has a **Delete unreadable files** button that empties quarantine, protected
  files included, after a confirmation and the device unlock. Both lifetime figures are reasoned,
  not instrumented.

## 7. Verifying a file

`Mp4Inspector` performs a **top-level box scan** — it walks the MP4 box structure looking for
`ftyp`, `moov` and `mdat` — and returns one of:

| Verdict | Meaning |
| --- | --- |
| `Playable` | structure is sound; duration, dimensions and rotation extracted |
| `TruncatedNoIndex` | `mdat` present but no `moov` — the muxer never wrote the index |
| `Empty` / `Malformed` | not a usable MP4 |
| `Missing` | the file is gone |

`TruncatedNoIndex` is the interesting one, and it is named honestly: the video data is probably
all there, but without a `moov` atom no ordinary player will open it. Roadguard quarantines such a
file, reports the verdict verbatim, and at start-up tries to rebuild a separate playable copy
(§6.1), refusing anything it is unsure of. The quarantined original is never altered, so it is
still there for a tool like `untrunc` or `ffmpeg`. The rebuilding runs after the recorder has
been released, never in the recording path.

## 8. Failure modes and what happens

| Failure | Behaviour |
| --- | --- |
| Card removed mid-recording | the recorder reports the volume is gone and keeps retrying; recording resumes by itself when the card is back. Roadguard does not silently switch volumes — that would scatter a drive's footage across two devices |
| Volume full despite the reserve | trim, then retry; if the trim frees nothing (all protected), report it and retry once a minute rather than thrash |
| Free space below the reserve at start-up | recording does not start; the Storage screen explains what to free |
| Write error mid-segment | classified by `handleFinalizeError`; the file is inspected and kept if playable, and recording is restarted with backoff for as long as the session lasts (`docs/architecture.md` §3.2) |
| Phone switched off while recording | the shutdown broadcast closes the current file first |
| Battery flat while recording | recording stops cleanly at 3 % — on battery, or on a charger whose level is falling — and the clip is closed; in battery-safe mode clips are capped at 60 s, so a phone that dies sooner has at most a minute in the open clip, which is quarantined and salvaged if it can be (§6.1). A session cannot be started on a battery already at the floor |
| Chosen volume not mounted at start | recording refuses with a "storage volume is not available" blocker rather than writing onto another volume, and reconciliation stands down |
| App crashes (an exception in Kotlin or Java code) while recording | the crash finaliser stops the recording and waits up to 2.5 s for the clip to close before the process dies (`docs/architecture.md` §3) |
| App killed, native crash or power loss while recording | the clip in progress is repaired, or quarantined and salvaged if it can be (§6.1), on the next start, and a notification offers to resume recording with one tap |
| Database corrupt or deleted | the reconciler adopts every file it finds and re-applies protection from sidecars. No footage is lost |

## 9. Storage per hour

Storage consumption depends on the codec and bitrate the *device* chooses, which Roadguard
cannot control (see `docs/architecture.md` §9). The Storage screen therefore reports a
**measured** rate from the files this device has actually written, and shows loop coverage
derived from it — not a table of nominal figures.

`docs/benchmarking.md` gives the arithmetic and the ranges to expect, and is explicit that
those figures are calculated, not measured on the target hardware.

## 10. What has been verified

| Claim | Status |
| --- | --- |
| Reserve, budget, trim trigger/target arithmetic, including edge cases at zero and at the cap | **Verified** — unit tested (`StorageBudgetTest`) |
| Cleanup order is insertion order; quarantine lifetime, protection exemption and pressure trim | **Verified** — unit tested (`StorageBudgetTest`, `StorageHygieneTest`) |
| `keepNewest` prevents deleting the newest segments under any budget | **Verified** — unit tested |
| A trip and its GPX track are removed only once its last clip is gone, never while recording | **Implemented and reviewed;** the pruning runs inside the same cleanup and delete paths as the footage, and needs a real Room database to test end to end |
| Protected segments are never cleanup candidates | **Verified** — unit tested |
| Reconciler repair table, both phases, and salvage | **Unit tested under Robolectric** — `StorageReconcilerTest` runs against an in-memory Room database and a real temporary folder, and `Mp4SalvageTest` against clips cut short. Not run on a phone; salvage has not been checked against a file truncated by a phone's own muxer (§6.1) |
| Behaviour when a microSD card is physically removed mid-recording | **No recorded test result.** Roadguard has recorded real drives on phones, but no test of pulling a card mid-recording has been written down |
| Sustained write behaviour on low-end eMMC over hours | **No recorded measurement.** Roadguard has recorded real drives on phones, but no write-rate or timing figure from them has been written down |
