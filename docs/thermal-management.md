# Thermal management

A phone recording video continuously in a windscreen cradle, in the sun, is close to a
worst-case thermal load: the camera sensor, the ISP, the video encoder, the display, the GPU
(map and overlays), the GNSS receiver and — usually — a charger are all working at once, inside
a sealed plastic and glass case with no airflow.

Roadguard treats this as a first-class subsystem with its own engine, its own policy ladder and
its own test harness, rather than as a few `if (hot)` checks.

> **Validation status, stated up front.** No Roadguard thermal figure in this document or in
> the app has a recorded measurement from a physical Motorola Moto G04, a Motorola Edge 60
> Fusion, or any other phone. Roadguard has been driven with on real phones, but no thermal
> reading from those drives has been written down. Every threshold is a reasoned starting point;
> every number the app displays carries a provenance tag; and §7 below is the procedure for
> replacing reasoning with measurement. See also `docs/testing.md`.

---

## 1. Signals, and how much each is trusted

| Signal | API | Trust | Used for |
| --- | --- | --- | --- |
| Thermal status | `PowerManager.getCurrentThermalStatus()` + `addThermalStatusListener` | High when present. Coarse (7 values) and **lags**: by the time it says `SEVERE` the platform is already throttling. | Escalation |
| Thermal headroom | `PowerManager.getThermalHeadroom(forecastSeconds)` | High when present, and *leading* rather than lagging. Not implemented by every vendor; can return `NaN`. | **Primary early warning** |
| Battery temperature | `ACTION_BATTERY_CHANGED` → `EXTRA_TEMPERATURE` | Low. Lags SoC temperature by minutes and is dominated by charging, not by encoding. | Fallback **only** when neither of the above is available |

The last row matters. Battery temperature is a genuinely bad proxy for SoC temperature: a phone
on a fast charger reads hot while its SoC is idle, and a phone encoding 1080p can throttle
while its battery is still cool. So `ThermalPolicy.classify` consults battery temperature
**only** when `reading.status == null` and `reading.headroom` is null-or-NaN. Otherwise it is
recorded for display and ignored for decisions.

`ThermalMonitor` records which signals produced each reading in `ThermalReading.sources`, and
that set is carried all the way to the Diagnostics screen and the exported report.

## 2. Levels

Four levels, deliberately coarser than the platform's seven, because several mitigations can
only be applied at a segment boundary and the recorder needs a small number of *stable*
operating points:

| Roadguard level | Entered when | Meaning |
| --- | --- | --- |
| `Normal` | headroom < 0.80, status ≤ `LIGHT` | Nothing to do |
| `Elevated` | headroom ≥ 0.80, or status `MODERATE` | Warm. Shed optional work and dim the screen — **do not touch recording quality** |
| `High` | headroom ≥ 0.92, or status `SEVERE` | Hot. Reduce what each frame costs, **keep the resolution**, stop rendering the map |
| `Critical` | headroom ≥ 0.99, or status ≥ `CRITICAL` | Throttling. Preserve a valid recording above all else, in short clips |

Battery-temperature fallback thresholds, used only when nothing better exists: 41 °C, 44 °C,
47 °C.

**Headroom thresholds are set below 1.0 on purpose.** `getThermalHeadroom()` returns a
normalised value where 1.0 means throttling is imminent. Acting at 0.80 gives the recorder time
to change profile *at the next segment boundary* instead of being throttled mid-segment, which
is what produces dropped frames and truncated files.

## 3. The ladder

Every field of a `ThermalPlan` is a **ceiling, not a command**: the recorder combines the plan
with the user's settings and the device profile, and only ever reduces.

| Mitigation | Normal | Elevated | High | Critical |
| --- | --- | --- | --- | --- |
| Screen dimmed after 30 s untouched, whatever the setting | no | **yes** | yes | yes |
| Map rendering | Full | Reduced | **Frozen** | **Off** |
| Burned-in video overlays | on | on | **off** | off |
| Second camera | allowed | off | off | off |
| Video stabilisation | allowed | off | off | off |
| Night assist | allowed | allowed | off | off |
| Location interval | 1 s | 2 s | 2 s | 5 s |
| Weather refresh | 15 min | 30 min | 60 min | 120 min |
| **Resolution step-down** | 0 | **0** | **0** | 2 |
| **Frame-rate cap (recording)** | — | **—** | 24 fps | 24 fps |
| **Bitrate scale** | 1.00 | **1.00** | 0.85 | 0.70 |
| **Longest clip** | setting | setting | setting | **60 s** |
| Reduced UI animation | no | yes | yes | yes |
| User warned | no | no | **yes** | **yes** |
| **Recording continues** | yes | yes | yes | **yes** |

What the map row means on screen: `Full` follows the vehicle with a camera animation;
`Reduced` moves the map once per fix with no animation and at most five frames a second;
`Frozen` and `Off` both take the map off screen, which frees its GPU work entirely, and show a
"paused for heat" placeholder. (The plans always set a map budget, but nothing used to read it,
so the map animated at full rate however hot the phone was. `MapWorkBudget.forRenderBudget` now
applies it.)

Read the `Elevated` column carefully: it is entirely free of recording changes. That is the
design. The display, the map, the preview, stabilisation and the second camera all cost real
power and contribute nothing to the evidence, so they are spent first; the screen goes first of
all, because it costs real power and records nothing. Resolution is what makes a number plate
readable, so it is the *last* thing Roadguard gives up: at `High` the phone keeps every pixel and
pays with frame rate, bitrate and the burned-in overlay instead (the overlay adds a GPU pass to
every frame, and losing it costs a timestamp drawn on the picture, not detail in the picture).
Only `Critical` lowers the resolution. Recording itself is never given up at all.

At `Critical` clips are also capped at 60 s, so a thermal shutdown loses at most a minute of
footage that has not been closed. The cap applies to the clip already running as soon as the
level is reached; the segment-length setting itself is not changed.

The screen row works with the *While recording, dim the screen* setting: from `Elevated` up, a
setting of "Keep the screen bright" is raised to a dim, and "Black screen after 30 seconds" stays
black. As with the setting, it applies only while recording and only after 30 s without a touch
(`docs/architecture.md` §13).

The two user-visible messages, shown as a banner on the driving screen, are:

* **High** — "Device is hot. To keep recording at full resolution, Roadguard has dimmed the
  screen, paused the map, turned off the burned-in overlay and lowered the frame rate."
* **Critical** — "Device is very hot. Roadguard is recording at reduced resolution in one-minute
  clips and has turned off the map and overlays to stay running. Improve airflow or shade the
  phone."

## 4. Hysteresis

Rebinding the camera costs a segment boundary, so flapping between levels is itself a
reliability problem.

* **Escalation is immediate.** Heat is a real risk and waiting makes it worse.
* **De-escalation requires the cooler reading to hold for `DEESCALATE_HOLD_MS = 90 s`**, and
  then steps down **one level at a time**. A brief cool patch — a tunnel, a cloud, a moment in
  shade — cannot jump from `Critical` straight back to `Normal`.

`ThermalPolicyTest` covers this directly: immediate escalation, no de-escalation
before the hold expires, single-step de-escalation after it, and the interaction of the three
signal sources.

## 5. What is applied when

| Mitigation | Applied |
| --- | --- |
| Screen dimming, map budget, UI animation, location interval, weather interval | **Immediately.** None of them touch the encoder. |
| Longest clip | **Immediately**, by closing the running clip sooner — never by rebinding. A cap that lifts applies from the next clip. |
| Resolution, recording frame rate, bitrate, stabilisation, overlay burn-in, second camera | **At the next segment boundary only.** These are bind-time properties of the CameraX session; changing them mid-segment means truncating the file. |

`ThermalPlan.requiresRebindFrom(previous)` is what decides which bucket a change falls into,
and `SegmentPlanner` schedules the boundary.

### Battery-safe mode on top of the ladder

Battery-safe mode (`PowerPolicy.restrain`) adds its own ceilings to whatever the thermal level
allows, and every one of them only tightens: at least `Reduced` map rendering, no second camera,
stabilisation or night assist, recording capped at 720p (`qualityCeiling = "HD"`, a ceiling
rather than a step so a 720p device is not pushed to 480p) and 30 fps, GNSS every two seconds,
weather every 30 minutes at most, reduced UI animation, and clips of at most 60 s — which saves no
power but limits what is lost if the phone dies anyway. Overlays and bitrate are left alone.
Battery-safe mode comes on with Battery Saver, when power is disconnected and the power setting
asks for it, at or below the battery-safe threshold on battery, and also on a charger too weak to
keep up: a phone that reports charging while its level falls is treated like one on battery
(`docs/troubleshooting.md` has the details). Its recording changes follow the same
segment-boundary rule, and a change applies only once it has held for a minute, so a flickering
car charger cannot rebind the camera every clip. This is the single most important rule in the
thermal design: **no thermal event ever cuts a recording short.**

## 6. The test harness

`SimulatedThermalSource` implements the same `ThermalSource` interface as
`AndroidThermalSource` and can be swapped in at runtime from the Diagnostics screen. It offers
five named scenarios:

| Scenario | Status | Headroom | Battery | Expected level |
| --- | --- | --- | --- | --- |
| Normal | `NONE` | 0.20 | 28 °C | `Normal` |
| Warm | `LIGHT` | 0.65 | 36 °C | `Normal` |
| Elevated | `MODERATE` | 0.84 | 41 °C | `Elevated` |
| Throttling | `SEVERE` | 0.95 | 44 °C | `High` |
| Severe | `CRITICAL` | 1.00 | 48 °C | `Critical` |

### Simulated is never allowed to look measured

This is a specification requirement (§35) and it is enforced in three places:

1. `ThermalReading.sources` contains `ThermalSignalSource.Simulated`.
2. `DiagnosticsCollector` maps that to `Provenance.Simulated`, whose display suffix is
   `[simulated]` — and the Diagnostics screen renders that tag in the *critical* colour, loudly,
   while `[measured]` and `[inferred]` are rendered quietly.
3. The exported diagnostics report begins with the line: *"Values marked [simulated] came from
   the developer thermal harness and are not measurements."*

The provenance vocabulary is used throughout Diagnostics, not just for thermal:
`PlatformReported` (read from an Android API), `Measured` (Roadguard measured it on this
device), `Inferred` (derived from other values), `Simulated` (the harness), `Unavailable` (the
platform did not answer).

## 7. How to replace reasoning with measurement

This is the procedure a maintainer with hardware should follow. Until someone does, the
thresholds stay as documented starting points.

**Rig.** Phone in the windscreen cradle it will actually live in. Charger connected, as it will
actually be. Ambient temperature recorded. An Australian summer afternoon is the case that
matters; a bench at 22 °C proves nothing.

**Procedure, per device and per profile (Auto, 1080p30, 1080p60, 4K if offered):**

1. Note ambient temperature and starting battery level.
2. Start recording with the map visible and overlays on — the realistic configuration.
3. Every 60 s, capture from the Diagnostics export: thermal status, headroom, battery
   temperature, current `ThermalLevel`, the active `RecordingProfile`, and segment file sizes.
4. Run for **90 minutes minimum.** Thermal steady state on a phone takes 20–40 minutes; a
   10-minute test measures nothing but the heat capacity of the case.
5. Record the wall-clock time of the first escalation to each level, and whether any segment
   was dropped, truncated or short.
6. Repeat with the screen off after 2 minutes — the display is a large share of the load, and
   this is how the app will usually be used.

**What to conclude:**

* If escalation to `Elevated` happens within a few minutes on every run, `HEADROOM_ELEVATED`
  is too low for that device and is costing map quality for nothing.
* If frames are dropped or a segment is truncated *before* `High` is reached, escalation is too
  late — lower the thresholds, do not add mitigations.
* If `Critical` is reached and the device still throttles, the ladder is not deep enough:
  consider a `Baseline`-tier resolution floor rather than a further bitrate cut.
* Record the numbers in a new `docs/measurements/` file with device, ambient temperature, date
  and cradle, and update the constants in `ThermalPolicy` in the same commit.

## 8. What has actually been verified

| Claim | Status |
| --- | --- |
| The ladder escalates and de-escalates as specified, including the 90 s hold and single-step descent | **Verified** — unit tested (`ThermalPolicyTest`) |
| Battery temperature is ignored when a platform signal exists | **Verified** — unit tested |
| A thermal change never rebinds the camera outside a segment boundary | **Verified in policy** — `SegmentPlannerTest` and `ThermalPlan.requiresRebindFrom`; **no recorded test on a phone** |
| Simulated values are tagged as simulated everywhere they surface | **Verified** by code inspection and by the provenance type |
| The thresholds are correct for a Moto G04 in an Australian summer | **No recorded measurement.** This is reasoning, not measurement |
| Recording survives `Critical` on real hardware | **No recorded test result.** Roadguard has been driven with on real phones, but no record says whether any drive reached `Critical` |
| On a real phone, clips at `High` stay at full resolution and the banner and dimming appear | **No recorded test result** — one of the drive checks in `docs/testing.md` |
