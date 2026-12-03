# Indoor ERG: research and plan

**Status:** research only. No app code changed. UI below is a design note; mockups on the Karoo 3
frame come next, before any build.

**Goal (rider's words):** "If I loaded an interval session and I have a profile with GPS turned
off, and a trainer hooked up, that I can load a workout here, have it run ERG."

## What we found

### 1. The Karoo already controls the trainer

The Karoo itself runs smart trainers over **ANT+ FE-C**. Once a trainer is paired it adds a
trainer page to the Control Center (device shot: `device/01-karoo-trainer-control.png`):

- Header "Trainer 28436", mode card (**ERG** selected, 4 modes), target **120 W**, − / + buttons,
  Spin Down.
- Modes without a Karoo workout: **ERG** (target watts in 5 W steps), **Resistance** (% in 5 %
  steps), **Grade** (sim, 1 % steps), **Read-Only** (record power, don't control the trainer).
- With a Karoo workout loaded: **ERG** (follows the workout, ± 1 % trim) or **Read-Only**.
- Hammerhead's notes: control is **ANT+ FE-C only** (no Bluetooth FTMS control documented), and
  structured workouts only come from **TrainingPeaks** or **.FIT / .ZWO uploaded to the
  Dashboard**. Read-Only exists precisely "while another device or platform controls your
  trainer".

So the Karoo is not passive: in ERG mode with no workout it holds the trainer at its own target
(120 W in the shot). Anything we do has to coexist with that.

### 2. The rider's setup (from the Karoo's logs)

- Trainer: **Wahoo Fitness**, ANT+ device number **28436**, seen as two sensors: FE-C
  (`28436-17-5`, device type 17 = fitness equipment) and power (`28436-11-5`, type 11). Model
  number 40, software 0.7. The rider confirmed it is a **Wahoo KICKR CORE**. It does ANT+ FE-C
  and Bluetooth (FTMS on current firmware), so option C stays possible on the same trainer.
- Paired over ANT+, so the trainer's Bluetooth side is free.
- Installed on the Karoo: `com.dsi.ant.plugins.antplus` **3.7.00** (ANT+ Plugin Service),
  `com.dsi.ant.service.socket` 4.15.20 (ANT Radio Service). The Karoo's own sensor service uses
  its own ANT channels ("CustomAnt"), not the plugin service.

### 3. The SDK (karoo-ext 1.1.9)

- **No trainer, ERG or target-power API.** Nothing lets an extension tell the Karoo "set ERG to
  X W" or switch its trainer mode.
- `ActiveRideProfile` → `RideProfile.indoor` ("designated as indoor with no GPS"): our switch
  for "indoors only".
- `SavedDevices` event: the rider's paired sensors with `connectionType` (ANT_PLUS / BLE),
  `id`, `supportedDataTypes`. We can find the FE-C trainer and its ANT device number here, so
  **no scanning or pairing UI is needed** in our app.
- `RequestAnt` / `ReleaseAnt`, `RequestBluetooth` / `ReleaseBluetooth`: keep the radio on while
  we use it.
- Workout data types (`WORKOUT_POWER_TARGET`, `WORKOUT_PRIMARY_TARGET`, `WORKOUT_INTERVAL_COUNT`,
  `WORKOUT_REMAINING_INTERVAL_DURATION`, …): these describe **Karoo's own workout player**. We
  could read them, but there is no effect to skip, go back or pause Karoo's player.
- Extensions can also be **sensor providers** (`scansDevices`, `startScan`, `connectDevice`,
  emit `OnDataPoint`). Not needed for the recommended path; noted as a fallback (see option C).

### 4. Other extensions

No public Karoo extension controls a trainer (checked the awesome-karoo list and GitHub topics).
Workout+ shows targets only; karoo-wattspeed derives speed from power indoors. Extensions that
talk to hardware themselves use their own stack, not karoo-ext:

- Karoo-KRemote (ANT+ remotes): **ANT+ Plugin Service** (`AntPlusGenericControllableDevicePcc`),
  works on the Karoo without extra manifest permissions. Proves third-party ANT+ plugin access
  works on this device.
- karoo-wahoo-headwind (fan), veloVigil (Polar H10): plain Android BLE / vendor SDK, need
  `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` granted at runtime. veloVigil had to unpair the sensor
  from the Karoo first and fight bonding drops: BLE to a device the Karoo also uses is fragile.

## Options

| | How | Keeps our jumps / pause / screen | Effort | Risk |
| --- | --- | --- | --- | --- |
| **A. Karoo's player** | Put the workout on the Karoo (FIT/ZWO via Dashboard or TrainingPeaks), Karoo runs ERG, our screen reads `WORKOUT_*` | **No.** Karoo's player drives; we can't jump back, restart, or pause it | Low | Low. Built-in, Hammerhead's safety |
| **B. ANT+ FE-C from our app** (recommended) | Our app opens the trainer through the ANT+ Plugin Service (`AntPlusFitnessEquipmentPcc`) and sends target power; the Karoo stays paired for data, in **Read-Only** | Yes, all of it | Medium | Medium: two controllers if the Karoo isn't Read-Only |
| **C. BLE FTMS from our app** | Our app connects to the trainer's Bluetooth side (Wahoo supports FTMS on current firmware) and writes "Set Target Power" | Yes | Medium–high (permissions, bonding, reconnects) | Medium; same two-controller issue |

Option A is the zero-code fallback and worth knowing about, but it gives up exactly what
Interval Screen exists for (jumps both ways, restart, pause with time kept).

## Recommendation: B, ANT+ FE-C through the plugin service

Why:

- The trainer is already on ANT+, the plugin service is installed, and KRemote shows third-party
  plugin access works. ANT+ is broadcast: the trainer is the master, several displays can listen
  on their own channels and any of them can send control pages. The Karoo keeps recording power
  and cadence from its own channel, untouched.
- The trainer's ANT device number comes from `SavedDevices`, so the rider pairs once (in Karoo
  Sensors, as today) and our app just follows. No scan screen.
- FE-C page 49 "Target Power" has 0.25 W resolution, so ramps can be smooth (send ≥ 1 s apart,
  only when the target moves ≥ 2 W).

The one hard rule: **the Karoo must not also drive ERG.** In ERG mode with no workout the Karoo
holds its own target (e.g. 120 W). If it re-sends that target, the trainer flips between the two.
Rider sets the Karoo's trainer card to **Read-Only** (one tap in the Control Center), and the
app **tells them on the screen when it isn't** (see "Detecting that the Karoo isn't in
Read-Only" below). Open questions to test: does Read-Only stick between rides, and does the Karoo re-send its ERG target
periodically or only on change? If it only sends on change, our commands simply win after the
Karoo's last one, but we still ask for Read-Only.

Option C stays as the plan B if the FE PCC can't open the trainer while the Karoo holds its
channel, or for riders whose trainer is Bluetooth-only.

## Behaviour: what ERG does in each situation

ERG is **on** only when all are true: ride profile `indoor`, ERG enabled in Settings, a workout
loaded, trainer found in `SavedDevices` and the FE-C connection is up, ride recording.

| Situation | Trainer target |
| --- | --- |
| Interval running | `currentStep.targetAt(elapsed)` (ramps update each second) |
| Range step (e.g. 80–85 %) | Middle of the range (= `targetAt`, already the avg) |
| Jump countdown (5 s) | Stay on the current interval; switch when the jump lands |
| Jump lands / restart interval | New step's target right away |
| Workout paused (our ⏸) | Drop to a **recovery target** (setting, default 50 % FTP, ≥ 80 W) so the rider can spin easy |
| Ride paused (Karoo pause) | Same recovery target. Most trainers ease off anyway when cadence stops |
| **Resume** (our ▶ or the Karoo's) | **Soft start:** ramp from the recovery target up to the interval's target over **10 s** (linear, one step a second: 120 → 300 W goes up 18 W a second). If the target itself moves meanwhile (a ramp step), the soft start aims at the moving target. A jump or ⏸ during the soft start cancels it |
| Workout finished | Recovery target, then hand back: switch to Basic Resistance 0 % |
| Ride ends / workout unloaded / ERG switched off in Settings | Send Basic Resistance 0 %, close the channel |
| Outdoor profile | Never open the trainer |
| Target above a cap | Clamp to `min(plan max × 1.05, FTP × 2)`; never send > 1500 W |

Soft start is only after a pause (rider's request). Big steps inside the workout (e.g. 120 →
400 W at an interval change or a jump) are sent at once, as the workout says; Wahoo trainers
ramp the brake themselves. The soft start doesn't change the interval timer: it runs as normal
from the moment of resume.

## Detecting that the Karoo isn't in Read-Only

The SDK can't read the Karoo's trainer mode, so we ask the trainer instead. FE-C **page 71
(Command Status)** reports the *last control command the trainer received from anyone*: its
command ID, a sequence number and its data (e.g. target power). The ANT+ plugin exposes it
(`AntPlusFitnessEquipmentPcc` command-status request/event).

- **Before we send anything** (connected, ERG about to start): read page 71 twice, ~5 s apart.
  If the sequence number moved, or the last command is a target power / resistance / sim command
  we didn't send, another display is driving the trainer → the Karoo is in ERG, Resistance or
  Grade.
- **While we run ERG:** after each of our sends, page 71 should echo our sequence number and
  watts. If it shows a command that isn't ours (e.g. 120 W when we sent 250 W), the Karoo is
  fighting us.
- **Backup signal:** power settles at a steady value that isn't our target for 20 s+ with normal
  cadence.

What happens then: we **don't send targets** (no tug-of-war on the trainer) and the screen shows
the Read-Only notice (below) until page 71 goes quiet for ~10 s, then ERG starts by itself. We
recheck every 30 s during the ride, so switching the Karoo back to ERG mid-ride shows the notice
again.

Needs proving in test 3: that the KICKR CORE really reports other displays' commands on page 71,
and how often the Karoo sends when it's in ERG. If the Karoo only sends on change, the "before"
check can miss it, and the "while" check (echo mismatch) catches it at its next send.

## Safety and failure modes

ERG on FE-C is "last command wins and stays": if our app dies mid-interval, the trainer keeps
the last target. Mitigations, in order of importance:

1. **Rider can always take over:** stop pedalling (the brake releases as the flywheel stops), or
   open the Karoo Control Center and switch from Read-Only to Resistance or ERG. The Karoo then
   controls it. Document this in the guide.
2. **Hand back on every exit path:** ride end, unload, Settings off, outdoor profile, extension
   `onDestroy`, and a default uncaught-exception handler all send Basic Resistance 0 %.
3. **Hard cap** on any target sent (above).
4. **Link watchdog:** if the plugin reports the device dead/searching, show "ERG lost" on the
   screen and keep retrying with backoff; never queue stale targets, send the *current* one when
   the link returns.
5. **Command check:** request FE-C page 71 (command status) after each send; if the trainer
   hasn't accepted it within ~3 s, resend once, then show "ERG ✕".
6. **Conflict detection:** see "Detecting that the Karoo isn't in Read-Only". On a conflict we
   stop sending and tell the rider, rather than fighting the Karoo.
7. No high targets while not recording or in the first 3 s after start; the step's own target
   is used (warm-up is usually low anyway).

## What the rider sees (design note, to be mocked up on Karoo 3 frames)

**Interval screen** (all watts modes, light and dark):

- A small **ERG pill** next to the target tile label, e.g. `ERG 250 W`, in the tonal style of the
  existing tiles. States:
  - `ERG` green-tonal: trainer is following the target.
  - `ERG …` grey: connecting / waiting for the trainer.
  - `ERG ✕` amber: lost the trainer or commands not accepted; tap for a one-line reason
    ("Trainer not found").
  - `ERG ⚠` amber + notice: **the Karoo is controlling the trainer** (not in Read-Only).
  - Hidden outdoors and when ERG is off.
- **Read-Only notice** (when the Karoo isn't in Read-Only): a yellow box in the same place and
  style as "Workout paused", e.g. **"Karoo is controlling the trainer"** / "Swipe down → trainer
  → Read-Only". It stays until the conflict clears, then ERG starts and the box goes. Also an
  `InRideAlert` the first time it happens in a ride, so the rider sees it even on another page.
  Wording to settle in the mockup.
- When paused: the yellow "Workout paused" box gets a second line "ERG at 120 W" (the recovery
  target).
- Jump countdown: no change (ERG switches when the jump lands, like the timer).

**Settings page**, new section **Trainer (indoors)** under Karoo style:

- **ERG on indoor rides**: On / Off (default Off until tested).
- **Trainer**: read-only line showing the FE-C trainer from Karoo's sensors ("Wahoo · 28436"),
  or "No ANT+ trainer paired. Pair it in Karoo Sensors".
- **Recovery watts** (paused / finished): 50 % FTP (stepper).
- A one-line hint: "Set the Karoo's trainer card to Read-Only so only this app sets ERG."

Mockups (Karoo 3 frame, light + dark): ERG pill states on the main screen and gauge layout,
paused box with ERG line, Settings section. Need an OK before building.

## What to test on the rider's trainer

Trainer: **Wahoo KICKR CORE** (ANT+ 28436). Check its firmware in the Wahoo app before testing.

1. Plugin access: `AntPlusFitnessEquipmentPcc.requestNewPluginAccess` with device 28436 while
   the Karoo is connected. Does it open? Does the Karoo's power/cadence keep flowing?
2. Set 150 W from a debug broadcast (`DEBUG_REMOTE`-style) with the Karoo in **Read-Only**: does
   the trainer hold 150 W?
3. Same with the Karoo in **ERG 120 W**: who wins, does it flip back (= does the Karoo re-send)?
   Read page 71 with the Karoo in each mode (ERG, Resistance, Grade, Read-Only): can we tell
   Read-Only from the others? This decides how the Read-Only notice works.
4. Does Read-Only survive leaving the Control Center, a ride restart, a Karoo reboot?
5. Ramp: 150 → 300 W over 60 s at 1 Hz updates. Smooth?
   Soft start: pause at 300 W (drops to 120 W), resume: 120 → 300 W over 10 s, no jolt?
6. Kill the app mid-interval (`adb shell am force-stop`): trainer stays at last target? Can the
   Control Center take over right away?
7. Pull the trainer's power for 10 s: plugin states, reconnect time, ERG resumes?
8. Basic Resistance 0 % hand-back: does the trainer free up, does the Karoo still record?
9. Outdoor profile with trainer powered on: app never opens the channel.

All tests on a pedalling rider at low targets first (≤ 200 W), never install mid-ride.

## Build plan

1. **Spike (no UI):** add the ANT+ plugin library (`antpluginlib` 3.x, `com.dsi.ant:antplus`), a
   `TrainerLink` class: find the FE-C device in `SavedDevices`, `RequestAnt`, open the FE PCC,
   `setTargetPower(w)`, `releaseToResistance0()`, connection state flow. Debug receiver to set
   watts by `adb`. Run tests 1–4, 6–8. Go / no-go for option B (else option C spike with FTMS).
2. **ErgController:** combines `ActiveRideProfile.indoor`, `RideState`, the Settings switch and
   `WorkoutSession.state` into one desired target (table above), rate-limits sends (≥ 1 s, ≥ 2 W
   change, resend every 10 s as a keep-alive), clamps, and owns all hand-back paths. Unit tests
   for the target table (pause, soft start after resume, jumps, ramps, finish, outdoor).
3. **Safety:** uncaught-exception hand-back, watchdog, page-71 command check, Read-Only
   detection (don't send while the Karoo drives; recheck every 30 s).
4. **Design:** mockups of the ERG pill states, the Read-Only notice and the Settings section on Karoo 3 frames, A/B where
   there's a choice. Wait for OK.
5. **UI build:** `ScreenState` gets `erg: ErgStatus?`; ERG pill in `ScreenRenderer` (both
   layouts, Karoo style on/off); Settings section in `SettingsActivity` + `PlanStore`.
6. **Device test:** full workout on the trainer: ramps, jumps back and forward, restart, pause,
   finish, force-stop. Device screenshots (`device/NN-what-light|dark.png`) here.
7. **Guide:** `docs/guide/` page "Indoor ERG": set Karoo trainer to Read-Only, turn on ERG,
   what the pill means, how to take over if something goes wrong.

## Spike results (2026-11-06, branch `indoor-erg-spike`)

Code (removed again after this result, kept in the branch history): `TrainerLink.kt` (ANT+ plugin, FE-C) and the debug-only `DebugTrainerReceiver`
(`adb shell am broadcast -a com.daviddokakis.karoointerval.DEBUG_TRAINER -p com.daviddokakis.karoointerval --es cmd …`,
log tag `ErgSpike`). ANT+ Plugin library 3.9.0 from ant-wireless/ANT-Android-SDKs in `app/libs/`
(ANT+ Shared Source License, `app/libs/ANT-LICENSE.txt`). No watts were ever sent.

1. **Finding the trainer works.** `SavedDevices` lists it as `id=28436-17-5`, `ANT_PLUS`,
   "Trainer 28436", Wahoo Fitness, `TYPE_TRAINER_ID`. The device number is the first part of the
   id, so the app can pick the trainer by itself. (There's also an older, disabled
   "Trainer 30332".)
2. **The ANT+ Plugin Service can't receive on this Karoo.** `requestNewOpenAccess` for FE-C 28436
   → `SEARCH_TIMEOUT` (twice). A plain power probe for the same trainer (device type 11)
   → `SEARCH_TIMEOUT` too. The radio log shows the plugin opening its channel correctly (device
   0x6F14, type 0x11, 57 MHz, 4 Hz, network 1) but it never receives a message, while the Karoo's
   own channels 4 and 7 receive the trainer at 4 Hz the whole time. The plugin also logs
   "Could not set event buffer". Most likely Hammerhead's own ANT stack (`com.dsi.ant.server`,
   "CustomAnt") sets up the radio's networks its own way, so the plugin's ANT+ network doesn't
   work. **Option B as planned (ANT+ plugin) is a no-go on this Karoo.**

Next candidates:
- **C, Bluetooth FTMS** (recommended): the KICKR CORE's Bluetooth side is free (the Karoo uses
  ANT+). Needs `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` granted once ("Nearby devices"), scan for
  the trainer's FTMS service, Request Control, Set Target Power. Read-Only detection then comes
  from the trainer's FTMS status notifications (whether a KICKR CORE reports ANT-side target
  changes there is the thing to test) plus the power-vs-target check.
- B2, raw ANT channel through AntLib on the ANT+ network: likely hits the same network problem;
  only worth a quick try if FTMS fails.

### Bluetooth FTMS (option C), first results

Code: `FtmsLink.kt` (plain Android BLE, FTMS 0x1826), driven by the same debug receiver
(`--es cmd blescan | bleconnect --es addr … | blecontrol | blewatts --ei w … | bleramp … | blereset | bleclose`).
Permissions `BLUETOOTH_SCAN` (neverForLocation) + `BLUETOOTH_CONNECT` in the manifest; granted
with `adb shell pm grant` for the test (the real app asks once).

1. **Scan:** "KICKR CORE 6F14" (E9:04:D3:0C:93:5D) advertises FTMS. 0x6F14 = 28436, the ANT+
   device number in the Karoo's saved sensors, so the app can match the Bluetooth trainer to the
   one paired to the Karoo without a picker.
2. **Connect:** FTMS characteristics 2ACC, 2AD3, 2AD9, 2ADA, 2AD2, 2AD6, 2AD8. Feature: target
   power supported. Power range 0–2000 W, 1 W steps. Indoor Bike Data streams power and cadence.
3. **Request Control:** `SUCCESS`, while the Karoo stayed connected over ANT+ (its trainer
   and power channels kept receiving). Reset (release control): `SUCCESS`, then disconnected.

Not tested yet (needs the rider pedalling): who wins with the Karoo in ERG, whether the
trainer reports the Karoo's ANT-side target changes as FTMS status "target power changed"
(this decides the Read-Only warning), holding 150 W with the Karoo in Read-Only, the 10 s soft
start (120 → 200 W), and hand-back.

### Bluetooth FTMS, desk test without a rider (2026-11-11, branch `erg-ftms`)

The spike moved to the debug source set (`src/debug/FtmsLink.kt`, `DebugTrainerReceiver.kt`, the
Bluetooth permissions in `src/debug/AndroidManifest.xml`), so release builds can't touch a trainer.
Nobody on the trainer, test Karoo not recording. All control point writes answered `SUCCESS`:

1. **Scan, connect, subscribe:** KICKR CORE 6F14 found in about 1 s (RSSI −57), FTMS with target
   power, 0–2000 W in 1 W steps; Indoor Bike Data streams (0 W, cadence 0 at rest).
2. **Request Control, Start, Set Target Power 150 W:** all accepted.
3. **Ramp 120 → 200 W in 5 s:** six targets a second apart, each accepted within ~0.25 s.
4. **App killed (`am force-stop`) while in control:** the trainer dropped the link; a new connection
   connected, took control again and was accepted. The first command after a cold start was lost
   while the process started (the real app connects from its running service, so this only matters
   for adb tests).
5. **Target before Request Control:** the KICKR CORE accepts it (`SUCCESS`). The spec says
   `NOT_PERMITTED`; we always request control first anyway.
6. **Reset (hand back):** accepted.

No FTMS machine-status notification came for our own commands, as the spec says (it notifies
other clients). The Karoo doesn't have the trainer among its sensors any more (no FE-C device in
`SavedDevices`), so the "Karoo in ERG at the same time" test needs the trainer paired on the Karoo
over ANT+ first.

Still to test: who wins with the Karoo in ERG over ANT+, and whether the KICKR then sends
"target power changed" over FTMS (needs the trainer paired on the Karoo); holding a target and the
feel of ramps and the soft start (needs a rider); a trainer power cut and reconnect.

### The Karoo and our app on the same trainer (2026-11-11)

Trainer paired on the Karoo again over ANT+ ("Trainer 28436"; FE-C `28436-17-5` and power
`28436-11-5`). Our app held 150 W over Bluetooth while the rider changed the Karoo's trainer card:
ERG, +, Resistance, +, Read-Only. From the Karoo's own log (its FE-C page 71 command status):

| Karoo card | Karoo sent (ANT+ FE-C) |
| --- | --- |
| ERG | Target power 120 W (seq 1) |
| + | Target power 125 W (seq 2) |
| Resistance | Basic resistance 10 % (seq 3) |
| + | Basic resistance 15 % (seq 4) |
| Read-Only | nothing |

1. **The Karoo sends once per change, never again on its own.** Four taps, four commands, the
   same sequence number repeated in between. Read-Only sends nothing.
2. **Our app never hears about it.** No FTMS machine-status notification at all (no "target power
   changed", no "control permission lost") for any of the Karoo's four commands. So the trainer
   can't tell us that the Karoo is driving it.
3. **We keep control.** After the Karoo's commands, our next target (140 W) was accepted with
   `SUCCESS`. Both sides are "last command wins".
4. The Karoo only logs page 71 for a few seconds after its own commands; it didn't log our 140 W.

**What this means for the design:** the "Karoo is controlling the trainer" notice can't come from
the trainer. Because the Karoo sends only on a change, our app wins within a second if it resends
its target regularly (keep-alive every ~2 s instead of 10 s). A tap on the Karoo's card then gives
at most a ~2 s blip. Left to decide: drop the notice and keep the Read-Only hint in Settings, or
keep a notice driven by power-vs-target (needs a rider to tune).

**Decided (2026-11-11): resend, hint only.** The app resends its target every 2 s
(`ErgSendPacer`), and the "Karoo is controlling the trainer" notice and the `ERG !` pill state are
dropped. Settings keeps the one-line hint "Set the Karoo's trainer card to Read-Only".

### ANT+ after all: one channel per trainer (2026-11-24, issue #23)

Rider with an original Tacx NEO (T2800) on a Karoo 3 (Android 12, ANT adapter "BLJ07.00.01" on an
nRF chip, ANT Radio Service 4.15.20, ANT+ Plugins 3.7.00). The NEO's one Bluetooth connection was
the Karoo's (power, "Tacx Neo 22877"), so FE-C over Bluetooth never found it; the Karoo controls it
over ANT+ (FE-C `22877-17-5`).

Why the ANT+ spike above failed, found with a raw-channel probe (ANT Radio Service, `antradio`
log in system_server):

1. A raw slave channel for FE-C 22877 on the ANT+ network: `RX_SEARCH_TIMEOUT` after 25 s, while
   the Karoo's own channel 2 received the same trainer at 4 Hz.
2. A background scan on the ANT+ network heard other ANT+ devices at once, but never the trainer.
   So the radio and the network key are fine.
3. **The chip gives each message to the one channel tracking that master.** The trainer's
   messages always land in the Karoo's channel's slot, so a second channel to the same trainer
   (ours, or the Plugin Service's) can never find it. That's also why the plugin couldn't open the
   KICKR's FE-C *or* its power: the Karoo tracked both.
4. Trainer switched off on the indoor profile in Karoo Sensors: our channel found it in 0.5 s.
   Page 49 (150 W) went out, page 71 echoed it (`last=0x31 status=0 data=…58 02`). The Plugin
   Service (`AntPlusFitnessEquipmentPcc.requestNewOpenAccess` by device number) worked too:
   `setTargetPower` answered `SUCCESS`.

Built:

- **Settings › Trainer › Connection** (`ErgConnection`): Bluetooth (default, unchanged) or ANT+.
  Bluetooth stays the default: it lets the Karoo keep its own trainer pairing (Read-Only) and
  record from it, which ANT+ can't.
- `AntFecTrainer` (ANT+ Plugin Library 3.9.0, `app/libs/`): one ANT+ connection shared by ERG
  and the trainer sensor, open while either wants it.
- `TrainerSensor`: the extension now scans devices. With Connection › ANT+, Karoo Sensors › Add
  sensor lists the trainer (the ANT+ trainers in `SavedDevices`, plus the first FE-C heard by a
  wildcard plugin search) and the Karoo gets power, cadence and speed from the app's connection,
  so the ride records the trainer the app controls without the Karoo's own ANT+ pairing.
  Speed alone doesn't make the Karoo add up distance (the ride stays at 0 km), so the sensor also
  sends `TYPE_SPD_DISTANCE_DIFF_ID`, the metres since its last reading: the trainer's own FE-C
  distance count, else speed × time (`DistanceSteps`).
- `trainerPick`: ANT+ takes the number from the app's sensor in the Karoo's list, else from an ANT+
  trainer paired on the Karoo, and flags when the Karoo's own ANT+ trainer is on (it would take
  the trainer's messages). `SavedDevices` lists a sensor switched off on the profile with
  `enabled = false`.

### ErgPlanner (logic, no trainer yet)

`ErgPlanner.kt`, tested in `ErgPlannerTest`: one command a second from the workout state.

- Release (hand back) unless indoor profile, ERG on, recording and the workout started.
- Interval: its target (ramps second by second), capped at min(plan top + 5 %, 2 × FTP, 1500 W).
- Paused (ours or the Karoo's) and finished: recovery, 50 % FTP, at least 80 W (100 W without FTP).
- Resume: 10 s soft start from recovery to the target; a jump during it lands at full target.
- Heart-rate step: release (no watts to hold).
- Next step early (Settings › Trainer, Off / 2–6 s, default Off): a trainer takes a few seconds to
  follow a new target. The original Tacx NEO's power starts to move 4–5 s after the step and
  reaches 95 % of the new watts at about 6 s, the same with the Karoo's own ERG as with ours (ride
  files, 19 and 25 Nov 2026). So ERG follows the workout that many seconds ahead. Only the trainer runs early: the screen, the
  beeps and the lap change on time, so the ride file still scores each interval as written. Never
  past the workout's end, and never early into a heart-rate step (handed back on time).
- `ErgController` ticks with the workout's seconds and steps (else once a second), so a new
  target goes out as the step changes rather than up to a second later.

## Mockups, round 1

**Decided:** ERG pill goes in the **top row, next to the gear (A)**, on both the classic and the
gauge layout. Read-Only notice (in the Next up box), "PAUSED · ERG 120 W" paused box and the Settings
"Trainer (indoors)" section: **approved as shown**. Soft start after a pause added (no UI change).

`preview.html` (built from `preview.src.html` by `build.py`, on real Karoo 3 screenshots in
`base-*.png`, Karoo's floating back / play buttons removed):

- **Where the ERG pill goes:** A, top row next to the gear; B, interval row after
  "INTERVAL 1 / 16". Classic and gauge.
- **Pill states** (light + dark): `● ERG` green (following), `ERG …` grey (connecting),
  `ERG ✕` amber (trainer lost), `ERG !` amber (Karoo is controlling).
- **Karoo isn't in Read-Only:** the Next up box turns into a yellow notice, "KAROO IS
  CONTROLLING THE TRAINER / Swipe down → Trainer → Read-Only", until the conflict clears. Jumps
  still work from the remote meanwhile. Light, dark with a route, gauge.
- **Workout paused:** the yellow box reads "PAUSED · ERG 120 W" (the recovery watts).
- **Settings:** new "Trainer (indoors)" section under Karoo style: Off / ERG on, the trainer found
  in the Karoo's sensors, "When paused" stepper (50 % FTP · 120 W), Read-Only hint.

## Files

- `device/01-karoo-trainer-control.png`: Karoo's own trainer card in the Control Center (ERG,
  120 W, − / +, Spin Down), trainer connected over ANT+.

## Sources

- Hammerhead: [Karoo OS – Smart Trainer Integration](https://support.hammerhead.io/hc/en-us/articles/25559624673179-Karoo-OS-Smart-Trainer-Integration)
- [awesome-karoo](https://github.com/timklge/awesome-karoo) extension list
- [Karoo-KRemote](https://github.com/lockevod/Karoo-KRemote) (ANT+ plugin use on Karoo),
  [karoo-wahoo-headwind](https://github.com/vvrnv/karoo-wahoo-headwind),
  [velovigil-karoo](https://github.com/velovigil/velovigil-karoo) (BLE on Karoo)
- karoo-ext 1.1.9 source (vendored): `models/KarooEvent.kt` (`SavedDevices`, `ActiveRideProfile`),
  `models/KarooEffect.kt` (`RequestAnt`), `models/DataType.kt` (workout types),
  `extension/KarooExtension.kt` (sensor provider hooks)
- Bluetooth SIG FTMS spec (Request Control / Set Target Power) for option C
