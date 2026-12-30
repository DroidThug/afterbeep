# 0002 — SM8550 / ColorOS 17 Phase 1 Live Screening Stack

- **Status:** Shipped & verified on device (final visual check of `34ee3e8` pill offset open)
- **Date:** 2026-12-29
- **Target Device:** OnePlus 11 (`CPH2447`, Snapdragon 8 Gen 2 / SM8550 `kalama`, ColorOS 17 / Android 17)
- **Branch:** `feat/stage1-duplex-bridge` (`e95674f` → `34ee3e8`)
- **Related:** [0001-route-4-shell-helper.md](0001-route-4-shell-helper.md)

## Overview

Phase 1 turned Afterbeep's voicemail shell helper into a rootless, non-default-dialer, full-duplex **live call screening stack** on OnePlus 11 (ColorOS 17 / Android 17), using only a self-paired Wireless Debugging `uid 2000` daemon (no Shizuku, no Magisk, no `ROLE_DIALER`).

All screening and TRAI toggles (`autoDeclineTrai140`, `tagTrai1600`, `manualScreenOffer`, `liveScreenUnknown`, `liveScreenKnown`) remain strictly **opt-in (`false` by default)**.

## Architecture

```mermaid
flowchart LR
    subgraph Daemon["uid 2000 Shell Daemon (app_process)"]
        Router["OnePlusQualcommAudioRouter<br/>MODE_CALL_SCREENING / MODE_IN_CALL"]
        RX["AudioRecord<br/>VOICE_DOWNLINK 16 kHz mono"]
        TX["AudioTrack<br/>incall_music_uplink 48 kHz stereo"]
        Sess["DuplexAudioSession<br/>Route Gate + OP_UPLINK_DRAINED"]
    end

    subgraph App["dev.afterbeep App Process"]
        BC["BridgeClient<br/>127.0.0.1 TCP (auth token)"]
        Coord["ScreeningCoordinator<br/>Echo Gate + StateFlow"]
        STT["LiveTranscriber"]
        TTS["QuickReplyEngine<br/>48 kHz Master + WAV Cache"]
        Act["ScreeningActivity<br/>Compose Luma Veil"]
        Pill["ScreeningOverlay<br/>Stage 1 Pill"]
        A11y["ScreenPillAccessibilityService<br/>TYPE_ACCESSIBILITY_OVERLAY"]
    end

    RX -->|"OP_DOWNLINK_PCM (16k)"| BC
    BC -->|"OP_UPLINK_PCM (48k)"| TX
    Sess -->|"OP_UPLINK_DRAINED (epoch)"| BC
    BC <--> Coord
    Coord --> STT
    Coord --> TTS
    TTS --> BC
    Coord --> Act
    Coord --> Pill
    A11y -.->|"WindowManager"| Pill
    Router --- TX
```

## Key Hardware & OS Discoveries (SM8550 / ColorOS 17)

1. **`incall_music_uplink` is stereo-only with `maxOpenCount: 1`**
   - `dumpsys media.audio_policy` reports `AUDIO_FORMAT_PCM_16_BIT`, sample rates `8000 / 16000 / 48000`, `channelMasks: 0x0003` (**stereo only**), `maxOpenCount: 1`, `maxActiveCount: 1`.
   - Opening `CHANNEL_OUT_MONO` caused failures/inconsistency; both `DuplexAudioSession` and `Engine.playGreeting()` now upmix mono to stereo.

2. **Wedged `AudioOut_4D` (`rate=1.85–2.34`) and `-6` (`DEAD_OBJECT`) storms**
   - Rapid `AT::remove`/`AT::add` track churn and calling `pause()`/`flush()`/`play()` on the uplink `AudioTrack` trigger `ERROR_DEAD_OBJECT (-6)` storms and can detach the Qualcomm AudioReach/PAL `vsid` slot, causing writes to drain at ~2× speed into silence.
   - **Fix:** Keep a **single persistent 48 kHz stereo `AudioTrack`** alive with continuous 20 ms comfort-noise keepalive frames, backoff on `-6`, and **never** call `pause()`/`flush()`/`play()`.
   - **Non-root recovery if wedged:** Toggle Airplane Mode ON for 5 s → OFF (resets IMS/`vsid` sessions). If PAL leaked the `maxOpenCount=1` handle, reboot clears it.

3. **Opening-syllable `-49 → -65 → -32 dB` dip**
   - Cellular EVS/AMR-WB VAD/DTX and noise suppression stay closed during digital zeros or `-78 dBFS` idle comfort noise, swallowing the first ~20 ms transition after speech starts.
   - **Fix:** Keep continuous idle keepalive silent/low (per-frame LCG, avoiding 50 Hz periodicity), and ramp a soft 1-pole low-pass noise wake-up inside the pre-speech lead pad (`wakePeak = max(noiseAmp * 6.0, 800.0)` ≈ `-48 dBFS` RMS after the `0.1645×` LP attenuation), plus configurable in-app **Reply onset pad** (`0–300 ms`) and **Comfort noise floor** (`0–64 LSB`).

4. **ColorOS 17 Ear-Peek routing**
   - ColorOS 17 keeps the earpiece silent in `MODE_CALL_SCREENING` (mode `4`) even when RX mute params are cleared.
   - **Fix:** `AudioRouter.setLocalRxMuted()` switches `MODE_CALL_SCREENING ↔ MODE_IN_CALL`, and immediately re-asserts `setMicrophoneMute(true)` after `MODE_IN_CALL` so OEM HAL resets never leak room audio.

5. **ColorOS 17 lock-screen dialer & overlay restrictions**
   - Third-party `TYPE_APPLICATION_OVERLAY` windows are hidden over a secure keyguard (and stock `InCallActivity` re-fronts itself on `RINGING → ACTIVE`).
   - **Final pivot (best of both worlds):**
     - **Stage 1 (`RINGING_OFFER`):** Minimal `ScreenPillAccessibilityService` (`canRetrieveWindowContent="false"`, zero event snooping, `android:exported="true"`, locked down by `BIND_ACCESSIBILITY_SERVICE`) provides `TYPE_ACCESSIBILITY_OVERLAY` for a sleek floating **`Screen call` pill** — works on both locked (`BOTTOM | CENTER_HORIZONTAL`, `y = 46%`, clear of ColorOS's white swipe-to-answer button) and unlocked (`TOP | CENTER_HORIZONTAL`, `y = 22%`, below heads-up banner) screens. `FLAG_SECURE` is omitted so screenshots work during testing.
     - **Stage 2 (active screening):** Single Compose **Luma Veil** `ScreeningActivity` (`setShowWhenLocked(true)` + `setTurnScreenOn(true)` + `fullScreenIntent` + 450 ms post-answer re-fire). No duplicate pure-View active UI to maintain.

## Audio Pipeline & Non-Negotiable Invariants

- **Uplink (`QuickReplyEngine` → `DuplexAudioSession`):** Native **48 kHz** (`UPLINK_SAMPLE_RATE = 48_000`, `1920 B / 20 ms mono`, upmixed to `3840 B / 20 ms stereo` in daemon).
  - Catmull-Rom cubic upsampler (24 kHz / 22.05 kHz → 48 kHz; Hann-sinc only if downsampling).
  - Mastering chain: 2nd-order `100 Hz` Butterworth HPF → `+2.0 dB` peaking EQ @ `3.2 kHz` (`Q=1.0`) → `-14 dBFS` RMS gain → `tanh` soft-knee limiter @ `-1.5 dBFS` → `5 ms` fade-in / `10 ms` fade-out.
  - Buffer: `max(minBuf * 2, 3840 * 8)` (~160 ms at 48 kHz stereo); `80 ms` initial prefill in `streamPcmPaced`.
  - Disk cache in `cache/tts_cache/` with RIFF `fmt ` chunk parsing.
- **Downlink (`AudioRecord` → `LiveTranscriber`):** Stays **16 kHz mono** (`640 B / 20 ms`).
- **Route guard & exact drain echo gate:**
  - `addOnRoutingChangedListener` (unregistered in `releaseTrack()`) ignores callbacks while `awaitingRouteGate` is true; after `TYPE_TELEPHONY` (18) is confirmed, any flip away triggers `routeLost = true` → release + backoff.
  - Before the first real speech chunk, writes zeroed 10 ms frames (`1920 B`) up to 400 ms until `routedDevice?.type == TYPE_TELEPHONY`.
  - `totalWrittenFrames` tracks every frame written to the HAL track; `OP_UPLINK_DRAINED` emits with the exact remaining `pendingMs` (captured before clearing `speechPendingEmit`).
  - `ScreeningCoordinator` tracks `lastDrainedEpoch` so an early drain never stalls for the 500 ms fallback timer.

## Verified On-Device Results (OnePlus 11 / ColorOS 17)

- **Voicemail (`VOICEMAIL_DEFAULT`):** `1.000×` real-time pacing (`greeting.wav` 30.0 s + beep 0.6 s), clean `VOICE_DOWNLINK` capture (`-4.2 dB` peak).
- **One-tap `uid 2000` provisioning (`EngineController.kt`):**
  - `dumpsys deviceidle whitelist`: `user,dev.afterbeep,10049`
  - `SYSTEM_ALERT_WINDOW`: `allow`
  - `ACCESS_RESTRICTED_SETTINGS`: `allow`
  - `RUN_IN_BACKGROUND` / `RUN_ANY_IN_BACKGROUND`: `allow`
  - `enabled_accessibility_services` (append-only): preserved `com.joaomgcd.join`, `com.urbandroid.sleep`, and `com.x8bit.bitwarden`; appended `dev.afterbeep/dev.afterbeep.ui.ScreenPillAccessibilityService` (`accessibility_enabled = 1`, `Crashed services:{}`).
- **Live screening (`engine.log`, 7 consecutive calls, 22:16–22:19):**
  - Route gate ready in **0–5 ms**: `uplink track opened 48k stereo preferred=true routed=18` → `uplink route gate READY routed=18`.
  - `OP_UPLINK_DRAINED` fired cleanly on every utterance (`pendingMs=0` on normal end; real remaining `pendingMs=100, 120, 138, 158` on barge-in flushes).
  - **Zero `DEAD_OBJECT (-6)` errors** across all 7 calls.
- **Controls verified:** Live transcription in left-aligned bubbles, **Takeover** (`Answer Live`), **Ear-Peek** (`Listen In`), **Hang Up**, synthetic ringtone on auto-screened calls, and lock-screen **`Screen call` pill** rendering above ColorOS's dialer.
- **Idle thermal / compute:** `afterbeep-engine` *(renamed to `triage-engine` in Phase 3)* `0.0%` CPU idle, `dev.afterbeep` `0%` GPU idle, battery `35.9 °C`, skin `36.5 °C`, CPU `38.1–39.6 °C`.

## Phase 1 Commit Ledger

### Foundation & Bridge
- `e95674f` — Authenticated `127.0.0.1` TCP IPC, Luma Veil on answer, CI release APK build
- `fae3752` — Paced TTS WAV synthesis, off-main-thread bridge TX, scoped Luma Veil card, CI release signing
- `9070ed7` — CI `KEYSTORE_B64` shell env check
- `6aee00c` — Lazy `AudioTrack` recovery on `-6`, `RECORD_AUDIO` prompt, greeting echo gate
- `d290d2b` — Manual `Screen call` offer while ringing, dedicated screening opener, HAL drain fix

### Stability, `-6` Prevention & Audits
- `5e3e94d` — `-6` backoff, main-thread TTS init + tracing, lifecycle-gated Luma Veil, runtime bisect flags
- `7c2d713` — Preserve `config.json` flags, stereo `incall_music_uplink`, thread-safe track/TTS guards, premultiplied alpha
- `5363f67` — Non-blocking `OP_CMD_ANSWER`, reconnect stream swap, stale TX drop, strict reflection, `LiveTranscriber` gen guard, ring lock
- `b83ecef` — `ScreeningService` FGS crash fix (`startForeground` before `stopForeground`), stereo `Engine.playGreeting()`
- `e46875f` — Fix Kotlin smart-cast compile error in `QuickReplyEngine.onInit`
- `00f4092` — Single persistent stereo `incall_music_uplink` track + 20 ms keepalive; non-blocking hangup abort in `Engine`
- `c706e1a` — Single `silenceLocal` source of truth, split control/PCM flows, TTS disk cache + RIFF `fmt ` scan, `isStreaming` echo gate

### 48 kHz Broadcast Audio & DTX Fixes
- `030e650` — Anti-aliased Hann-sinc downsampler, RMS normalization, `commitPendingPartial()` on reply / 4 s timeout
- `ade4e6e` — Native 48 kHz stereo uplink + broadcast mastering chain
- `d96db78` — Catmull-Rom cubic upsampler, 2nd-order 100 Hz Butterworth HPF, +2 dB @ 3.2 kHz EQ, 160 ms buffer
- `3879204` — 100 ms leading pad + 5 ms/10 ms fades for TTS onsets
- `3ad0ed5` — 150 ms leading stereo silence in `Engine.playGreeting()`
- `6a85e88` — `±4 LSB` comfort-noise keepalive + 80 ms prefill
- `92421ed` — Per-frame LCG advance, Ear-Peek mic mute re-assertion, in-app *Reply onset pad* & *Comfort noise floor* sliders
- `2994acc` — Soft low-pass VAD wake-up ramp in lead pad; 450 ms post-answer `ScreeningActivity` re-fire
- `f8082db` — Scale LP `wakePeak` to `800.0` (~`-48 dBFS` RMS); skip synthetic ring on manual offers

### UX, Ear-Peek & Route Guard / Drain Gate
- `b53ded4` — Caller lines/partials as left-aligned chat bubbles, auto-scroll to live item
- `a305b59` — Switch `MODE_IN_CALL ↔ MODE_CALL_SCREENING` in `setLocalRxMuted()` for ColorOS 17 Ear-Peek
- `161ff77` — Persistent compact Luma Veil strip, wrap bubbles, chip dedupe/cooldown, labeled dock
- `34c63c5` — Opaque dark-glass `ScreeningActivity` (`#0B0C10`), `96.dp` ColorOS pill clearance, opt-in `SYSTEM_ALERT_WINDOW`
- `7a608a6` — **PR 1:** `UplinkRoute` watchdog, `OP_UPLINK_DRAINED` echo gate, one-tap `uid 2000` provisioning
- `45b948e` — **PR 2 (initial):** Two-stage pure-View `ScreeningOverlay`
- `cd08d46` — `scrollTo` focus guard, lock-screen notif dedupe, `!awaitingRouteGate` fix, `lastDrainedEpoch` race guard
- `e711998` — **Clean pivot (`-650` net lines):** Slim `ScreeningOverlay` to Stage 1 offer, restore Luma Veil `ScreeningActivity`, capture real `pendingMs`, zeroed 400 ms gate

### Accessibility Dialer Pill
- `d239fd7` — `ScreenPillAccessibilityService` (`TYPE_ACCESSIBILITY_OVERLAY`, zero event snooping) + append-only provisioning
- `343e44e` — Export `ScreenPillAccessibilityService` (`android:exported="true"`) for `system_server` bind
- `34ee3e8` — Move locked pill to `y = 46%` from bottom (clear of ColorOS answer button), frosted charcoal capsule polish, unlocked `y = 22%`

## Operational Notes

- Installing an updated APK updates only the app process — tap **Restart** on the Engine card in Settings to reload the `uid 2000` daemon and run provisioning.
- If `manualScreenOffer` is enabled in Settings, the Phase 1 toggle label was **“Show ‘Screen call’ button when ringing”** under **Settings → Live Screening (Beta)** *(moved to **Rules → Manual "Screen call" pill** in Phase 3)*.
- For background/testing builds on this Mac (no local JDK/Android SDK), compile verification runs on GitHub Actions (`DroidThug/triage`, branch `feat/stage1-duplex-bridge`).
