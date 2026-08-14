# AGENTS.md

Guidance for agents working in this repository. Read this before changing anything.

## What this is

An Android app for the **Mooshimeter**, a two-channel Bluetooth LE multimeter.

The repo is **mid-rewrite**. The original 2016 Java app could not build at all — jcenter and
maven.fabric.io are both gone, AGP 2.1.2 / Gradle 2.10 will not run on a modern JDK, and
`res/layout/legacy/` was a nested resource directory AAPT2 rejects. It is being replaced with
a Kotlin/Compose app targeting Android 17 (API 37), minSdk 31.

Work happens on `main`, which is the fork's default branch and holds the rewrite. `master` is
the untouched 2019 upstream state, kept for reference — do not commit to it. `origin` is the
fork; `upstream` is `mooshim/Mooshimeter-AndroidApp`, which is why **every `gh` command in this
repo needs an explicit `--repo nataloko/Mooshimeter-AndroidApp`** or it addresses the vendor's.

The plan and milestone list live at `~/.claude/plans/nifty-cuddling-meteor.md`. Every milestone
is written, and every one has now been exercised against a real meter — including the
side-by-side comparison against the vendor's app that M5 turns on. See "Answered on hardware".
Anything added from here starts unverified again: say which is which plainly rather than
implying otherwise.

**The protocol console is the first thing to open on a real meter.** Connect, tap `{}` on the
meter screen: it prints the node table and answers, on sight, whether this firmware carries the
`LOG:` download subtree and whether the tree stays inside the 128-node short-code space.

## Layout

```
protocol/     Pure-JVM Kotlin. Wire protocol and pure model logic. NO ANDROID.
app/          The Android app: BLE, Compose UI, preferences, simulator.
legacy-app/   The 2016 Java app. Reference for porting ONLY.
```

Three rules about layout, in order of how much damage breaking them causes:

1. **`:protocol` must never gain an Android dependency.** Its whole purpose is that the risky
   part — the wire protocol — runs on plain JUnit in seconds, with no emulator and no
   Robolectric. Its only dependencies are kotlin-stdlib and kotlinx-coroutines-core. If you
   need `android.util.Log`, use the `MeterLog` seam instead.
2. **`legacy-app/` is not in the build.** It is not in `settings.gradle.kts` and it will not
   compile. It exists so port work can grep the original. It gets deleted at M9.
3. **`Mooshimeter_1.0.55+(2590)_APKPure.xapk` in the repo root is load-bearing.** It is
   gitignored (`*.xapk`) but do not delete it. The vendor shipped v1.0.55 without ever
   publishing that source, and its dex is the only source of truth for the SD-log download
   protocol. What has been read out of it so far is written up under "The log protocol" below,
   so that work does not need repeating.

## Commands

```bash
./gradlew :protocol:test          # the suite that matters; ~10s, no device
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease    # exercises R8 + resource shrinking
```

## Toolchain — pinned deliberately

- **AGP 9.3.x. Do not bump to 10.x.** AGP 10.0.0-alpha01 raises the minimum JDK to 21; this
  machine runs JDK 17. Verified in `AndroidPluginBaseServices.minRequiredJavaVersion`.
- Gradle 9.5.0 is AGP 9.3's stated minimum and is what the wrapper uses.
- compileSdk/targetSdk 37, minSdk 31. The installed platform is `android-37.0`.

Two AGP 9 behaviours that will waste your time otherwise:

- **Do not apply `org.jetbrains.kotlin.android`.** AGP 9 has built-in Kotlin support and
  errors out if that plugin is also applied. `org.jetbrains.kotlin.plugin.compose` is still
  needed and still applied.
- **`Theme.Material.DayNight` does not exist** in the framework — that name belongs to
  AppCompat, which this app does not depend on. Light and dark are split across
  `values/themes.xml` and `values-night/themes.xml`.

`versionCode` comes from `git rev-list --count HEAD`. Never reintroduce anything that writes
to a tracked file during configuration; the old `version.properties` scheme did, which is why
the configuration cache could never be used.

## Platform traps already paid for

Each of these fails silently or crashes only on a device, never in a unit test.

- **Text-to-speech needs a `<queries>` entry for `TTS_SERVICE`.** Since targetSdk 30 the engine
  lives in a package the app cannot see by default, so `TextToSpeech` never becomes ready and
  the readout is simply silent. The only clue is `AppsFilter: ... BLOCKED` in logcat.
- **The `connectedDevice` foreground service type needs a *granted* Bluetooth permission**, not
  merely a declared one, at the moment `startForeground` runs — otherwise the platform throws
  `SecurityException` and kills the process. The service is therefore never started for a
  simulated session, and `startForeground` is wrapped anyway.
- **Compose `Canvas` does not clip to its own bounds.** A trace panned off the top or bottom
  will happily draw over the controls below it. `Modifier.clipToBounds()`.
- **Do not flip a `LaunchedEffect`'s key before awaiting inside it.** Doing so restarts the
  effect and cancels the work it was about to do — that is why the graph's pan/zoom hint never
  appeared until the order was swapped.
- **Test the release build on a device, not just `assembleRelease`.** It carries its own
  applicationId, so it starts with no runtime permissions granted — which is how the foreground
  service crash above was found. `assembleRelease` produces an unsigned APK; sign it with the
  debug keystore via `apksigner` to try it, and do not add a debug signing config to the
  release build type.
- **Do not sort the scan list by RSSI.** Signal strength updates several times a second, so a
  sorted list reshuffles under the user's finger and they tap the wrong device. First-seen
  order, always.
- **The continuity tone plays on the media stream, and that is deliberate.** `USAGE_MEDIA`, not
  the `USAGE_ASSISTANCE_SONIFICATION` it looks like it should be and not the Java's
  `STREAM_RING`. Both of those route to `STREAM_SYSTEM`, which the ringer switch mutes — so on
  a silenced phone shorting the probes did nothing at all, and since silence is *also* this
  feature's "no continuity" answer, the user cannot tell a muted phone from an open circuit.
  Because that puts the tone beyond the phone's own silent mode, the app carries its own mute,
  on by default, in the meter screen's bar. Do not "fix" the usage back without also solving
  that. Verify with `adb shell dumpsys audio | grep piid` — the track should read
  `usage=USAGE_MEDIA`, and `state:` should stay `stopped` for a full continuity cycle when muted.
- **The meter screen has two layouts, and adding a row to the wrong one hides the readings.** A
  `Column` gives its fixed-height children their height first and splits what is left between the
  weighted ones, so on a phone in landscape — about 310dp under the bar — the control rows kept
  theirs and both readings were squeezed to nothing. `MeterScreen` picks `ShortLayout` below 480dp
  of height and puts the channels side by side. Any new control row has to earn its place in both.
  Rotate the phone after touching that screen; nothing else catches it.
- **`ScanRecord.getBytes()` can exceed 31 bytes.** It hands back the advertisement *and* the
  scan response concatenated, so a record reaches 62. Any parser bound to 31 is wrong; there is
  a test pinned to a 32-byte record captured off the air.

## Answered on hardware

Verified against a real meter (`Mooshimeter-BS`, PCB 8, firmware 2018-03-28): scan, connect,
tree handshake (41 nodes, CRC `e9b18bb4`), live sample stream, autorange, the OUT OF RANGE
rule, the whole input list, and the continuity buzzer.

**The readings agree with the vendor's app.** Known voltages, currents and resistances read the
same in this app and in v1.0.55 on the same meter (2026-08-14) — the M5 side-by-side comparison,
and the last thing on the plan that hardware had not answered. It covers the three inputs a
reference is easy to come by for; diode, aux voltage and internal temperature were not part of
it, so they remain verified as *working* but not as *agreeing*.

Two bugs only hardware could show, both now fixed and tested:

- **The meter hangs up without a heartbeat.** It drops the link after ~20 s of silence from the
  phone; first contact disconnected at 32 s with status 19. `Mooshimeter.startHeartbeat` reads
  `PCB_VERSION` every 10 s, as the Java did.
- **LINK nodes are real, and this app depends on them.** An earlier reading of the Java
  concluded no LINK was reachable on any tree. Wrong: real firmware has
  `CH1:MAPPING:SHARED` and `CH2:MAPPING:SHARED`, and they are how both channels reach aux
  voltage, resistance and diode. A LINK's *own short name* is the path of its target. The app
  had been listing a bare "SHARED" entry that measures nothing, leaving four of seven inputs
  unreachable. `SimulatedTree` now has the same shape — it had duplicated the shared inputs
  under each channel, which was tidier and hid the bug.

**The log directory and download work on real hardware**, with a card fitted: `LOG:POLLDIR`
returns the ordered `INFO:` triples, files download to the exact `N_BYTES` the meter reported,
and the CSV is byte-clean once sampling is paused (see "The log protocol"). The card is mounted
at boot, so one inserted after power-up reads as `NO MEDIA` until the meter is restarted.

**Resolved, cause unproven:** on first contact the meter would not stream — `SAMPLING:TRIGGER` read back 2,
both channels on MEAN, and over 75 s it pushed `BAT_V` and `LOG:STATUS` on its own timer but
never a single `CH1:VALUE`. Opening the vendor's Play Store app once cleared it, after which
this app streams at ~8 Hz and has kept streaming through trigger cycling, a zeroed clock and
input changes. Ruled out as the cause: the clock (`TIME_UTC`, which the vendor app sets and this
app does not), the trigger value, the analysis mode and the channel mapping. The likeliest
remaining explanation is that the meter was left stalled by the repeated unclean disconnects
from the missing heartbeat. **A power-cycled meter streams to this app alone, with the vendor
app never opened**, so the app is not at fault. Not reproduced since the heartbeat landed. If it recurs, the console's notification
breakdown is the tool: it names every node the meter pushes, which is the only way to tell a
streaming meter from one that merely answers reads when the measured value is steady.

The BLE work was verified on a Pixel 8a (API 37) with no meter present, by scanning real
traffic and connecting to an ordinary BLE sensor. What that settled:

- **Service discovery works without `BluetoothGatt.refresh()`.** This was the plan's biggest
  open risk — the original reflectively called that hidden method and its comment claims
  discovery fails without it. A fresh connect to a never-before-seen device discovered services
  normally. Still unsettled: the case the comment actually describes, a meter whose service
  table another app has already cached. `GattConnection` retries the whole connect three times
  for exactly that.
- **The 10 s connect timeout and the retry loop earn their keep.** Against a sensor that only
  wakes to advertise, attempts 1 and 2 timed out and attempt 3 connected. Do not shorten either.
- **Android 17 replaced the `connectGatt` overloads** with
  `connectGatt(BluetoothGattConnectionSettings, Executor, BluetoothGattCallback)`. Worth using:
  `setAutomaticMtuEnabled(false)` declines the MTU exchange, which this 20-byte-framed protocol
  has no use for, and the older overloads cannot decline. The pre-37 path is still there for
  minSdk 31.

## Protocol invariants — do not "clean these up"

`protocol/` encodes a decade-old wire format. Several things look like bugs and are not.
Each has a test that fails loudly and a comment explaining why.

- **Short codes are never transmitted.** Both ends derive them by walking the tree depth-first,
  pre-order, self before children. Change the walk order and every notification decodes to the
  wrong node — with plausible-looking values.
- **String writes append a trailing NUL the length prefix does not count.** Pinned as literal
  expected bytes in `ValueCodecTest`. It is what has shipped for a decade.
- **CRC32 is computed over the compressed blob**, not the plaintext.
- **A tree may hold at most 128 addressable nodes**, because 0x80 is the write flag. Exceeding
  it throws rather than truncating. A real 2018 meter uses 41 of them.
- **A LINK resolves by its own short name**, read as a path from the root. PLAIN and LINK carry
  no short code, so they never appear in the console's node table — only in a tree walk.
- **VAL_U32 stays signed.** `ADMIN:CRC32` is read as U32 and written straight back as a decimal
  string; it only round-trips if both ends agree it is signed.
- A partially-arrived value must be **left in the buffer**, not discarded — that is how
  multi-packet strings and blobs reassemble.
- **A CHOOSER's value is an index into its children, and the names are firmware's to choose.**
  `REBOOT` is `NORMAL`(0)/`SHIPMODE`(1) on 2018 firmware. The Java hardcoded `REBOOT 1` for
  shipping mode and never recorded a name, so the index looked like the suspect — it was not.

One conclusion in the original plan was simply wrong, and hardware is why: it argued from two
disagreeing LINK resolvers that no real tree contains a LINK. Treat plan claims about firmware
as hypotheses until a meter confirms them.

### Reboot and shipping mode are deliberately absent

The app offers neither, and this is settled — **do not re-add them.** Established on a real meter
(PCB 8, firmware 2018-03-28, tree CRC `e9b18bb4`) on 2026-08-14:

- The write is correct. `dexdump` of the shipping v1.0.55 shows `enterShippingMode()` is exactly
  `tree.command("REBOOT 1")`, byte for byte what this app sent, and `SHIPMODE` really is child 1.
- The meter accepts it, echoes the new value back, and then **goes quiet on the link** — a
  console counter frozen at 157 notifications across 12 s proves it stops talking.
- But it does **not** reboot and does **not** hibernate. It keeps advertising, reconnects
  immediately, and was still advertising after five minutes fully disconnected with `REBOOT`
  latched at 1. The vendor's own Play Store app behaves identically.
- So neither command can be made to work, **and neither can be verified from the phone**: link
  silence is exactly what a hibernating meter and this firmware look like alike. The only
  discriminator is whether it still advertises, which needs a scan after the disconnect.

Offering a confirmation dialog, sending the byte, then announcing "Meter in shipping mode. Its
radio is off" is worse than offering nothing: someone stores a meter believing its radio is off
while it flattens its cells in a drawer. To store a Mooshimeter, take the batteries out.

Deviations from the Java are allowed, but each one must be named in a comment, justified, and
covered by a test. Three exist so far: unsigned U8/U16 decode, little-endian sample buffers at
every width, and a byte queue replacing per-byte `ArrayList.remove(0)`.

## The log protocol

Reverse-engineered from the v1.0.55 dex — node names from its string pool, sequencing from
`MooshimeterDevice.downloadLog` and the notification handlers it installs. Modelled in
`FakeMeterTransport` and driven by `MeterLogs`, so it is exercisable without hardware. **None of
it is verified against a physical meter.**

| Step | Wire |
|---|---|
| List files | write `LOG:POLLDIR 1` |
| One entry | notifications `LOG:INFO:INDEX`, then `:END_TIME`, then `:N_BYTES` |
| Download | write `LOG:STREAM:OFFSET <n>`, then `LOG:STREAM:INDEX <n>` |
| Data | `LOG:STREAM:DATA` notifications, ordinary multi-packet reassembly, appended verbatim |
| Cancel | write `LOG:STREAM:INDEX -1` |
| Delete | write `LOG:DELETE <n>` |

**Sampling must be paused for the duration of a download.** This is the one part of the log
protocol the wire format cannot survive on its own, and it corrupts data silently. A value over
19 bytes is sent as a first packet carrying the node's short code followed by continuation
packets carrying *no code at all*, so a sample notification arriving mid-blob is
indistinguishable from more log data. A real meter does interleave them: a 183-byte log
downloaded while streaming came back the right size with 24-bit ADC samples spliced into the
CSV — `,-<be fb ff>84864E-05` where `,-2.884864E-05` belonged. `MeterLogs` now writes
`SAMPLING:TRIGGER 0` before `LOG:STREAM:INDEX` and restores the previous value on completion or
cancel. Verified both ways on hardware, on the same file.

Three further things about it are easy to get wrong:

- **The triple is ordered.** `INDEX` *creates* the directory entry and the other two fill in the
  one it created (`MooshimeterDevice$25-$27`). Reordering silently attaches a size to the wrong
  file.
- **There is no end-of-file marker.** v1.0.55 decides a download is finished by comparing bytes
  on disk against `N_BYTES` (`MooshimeterDevice$28.onReceived`), and so does this app. That is
  also why resume needs no bookkeeping: the offset *is* the file's length.
- **There is no directory terminator either.** The meter just stops notifying, so "the listing
  finished" is a quiet period. `LogsViewModel` waits two seconds.

`refreshAll()` would sweep across `LOG:POLLDIR` and `LOG:STREAM:*`, where a read is not passive.
That is the concrete reason it was not ported, and there is a test asserting the fixed read list
never touches them.

## Out of scope — do not implement

- **OAD firmware updater.** Also a licensing problem: `legacy-app/.../OADActivity.java` is
  Texas Instruments' SensorTag code under terms forbidding reverse engineering and restricting
  use to TI devices, which is incompatible with this project's intended GPLv3.
- **Legacy meter support** (firmware older than build `1454355414`, Feb 2016). Such meters are
  shown in the scan list but marked unsupported.
- **The `SAMPLE_INTENT` broadcast.** Already half-broken; implicit broadcasts stopped reaching
  manifest receivers in Android 8.

## Conventions

- Commit as you go, one coherent change per commit, brief messages. Local git identity is
  already configured for this repo. Pushing is ask-first.
- Tests are the deliverable for anything in `:protocol`. Prefer a table-driven test over a
  comment asserting the same thing.
- Reference the original when porting: `legacy-app/src/main/java/...` with a line number, so
  the next reader can check the port.
- From M2 onward, verification needs the physical meter. Say plainly what is written but
  unverified rather than implying it works.
