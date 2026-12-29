# Triage (Afterbeep Fork) — Roadmap

Target device: **OnePlus 11 (CPH2447 · Snapdragon 8 Gen 2 / SM8550 · ColorOS 17 / Android 17)**
Branch: `feat/stage1-duplex-bridge`

## Non-Negotiable Invariants
- **SM8550 Audio Pipe:** Keep `DuplexAudioSession` at **48 kHz stereo** (`CHANNEL_OUT_STEREO`, `USAGE_VOICE_COMMUNICATION`) with per-frame LCG comfort-noise keepalive + Catmull-Rom/biquad mastering. **Never** call `AudioTrack.pause()` / `flush()` / `play()` (triggers `-6` `DEAD_OBJECT` track storms on OnePlus 11).
- **Strict Opt-In Defaults:** `autoDeclineTrai140`, `tagTrai1600`, `manualScreenOffer`, `liveScreenUnknown`, and `liveScreenKnown` MUST all default to `false`.
- **Rootless & Non-Default Dialer:** Self-paired Wireless Debugging `uid 2000` daemon only (no Shizuku, no Magisk, no `ROLE_DIALER`).

## Shipped & Verified
- [x] Rootless `uid 2000` full-duplex bridge (16 kHz `VOICE_DOWNLINK` RX + 48 kHz stereo `incall_music_uplink` TX)
- [x] Broadcast-mastered TTS replies (Catmull-Rom upsampling, 100 Hz HPF, +2 dB @ 3.2 kHz EQ, soft-knee limiter, disk WAV cache, DTX wake-up ramp)
- [x] `UplinkRoute` watchdog (`TYPE_TELEPHONY` 400 ms zeroed startup gate + `OnRoutingChangedListener`), exact `OP_UPLINK_DRAINED` echo gate with real `pendingMs=`, and one-tap `uid 2000` provisioning (`7a608a6`, `cd08d46`, `e711998`) — verified across 7 consecutive calls with zero `-6` drops
- [x] Compose **Luma Veil** `ScreeningActivity` + Ear-Peek (`MODE_CALL_SCREENING` ↔ `MODE_IN_CALL` with mic mute re-assertion) + synthetic ringtone on auto-screened calls
- [x] Lock-screen + unlocked floating **`Screen call` dialer pill** via minimal `ScreenPillAccessibilityService` (`TYPE_ACCESSIBILITY_OVERLAY`, zero event snooping, `FLAG_SECURE` removed, append-only `enabled_accessibility_services` verified preserving `join`/`sleep`/`bitwarden`) (`d239fd7`, `343e44e`, `34ee3e8`)

## Phase 1 — Lock Down the Daily-Driver Loop (Nearly Complete)
- [x] Verify `OP_UPLINK_DRAINED` + real `pendingMs=` and `uplink route gate READY routed=18` on device (0–5 ms, zero `-6` drops)
- [x] Confirm `settings get secure enabled_accessibility_services` preserves pre-existing services cleanly
- [x] Verify `Screen call` pill renders above ColorOS 17 lock-screen dialer and hands off into Luma Veil `ScreeningActivity`
- [ ] Final visual check of `34ee3e8` frosted pill positioning (`y = 46%` bottom locked / `y = 22%` top unlocked) on device

## Phase 2 — Live Voicemail, Per-Contact Greetings & Screening Inbox
*Note: iOS-style Live Voicemail does not need a separate engine—persisting screened sessions (audio + transcript) into the Inbox unlocks it natively.*
- [ ] **Dual-channel `StereoWave` recorder:** Record every screened call synced to the downlink capture clock (**Left = caller**, **Right = assistant uplink**)
- [ ] **Save screened calls to Inbox:** Persist both the stereo WAV and the live transcript so you can watch captions live, tap **Answer Live** mid-message, or let the caller finish and review it in Inbox
- [ ] **"Take a message" / Live Voicemail mode:** One-tap chip (or auto-screen option) that plays the opener and records passively without requiring manual follow-ups
- [ ] **Per-contact & unknown-number greetings (opt-in):** Separate custom voicemail / screening openers for saved contacts vs. unknown numbers, unified across voicemail and live screening
- [ ] **Dead-air `SilenceMonitor`:** Lightweight PCM-energy VAD (4.2 s silence → prompt caller; 2.5 s after final unanswered prompt → auto-hangup; paused 6 s while typing)
- [ ] **Voice consistency / pre-rendered 48 kHz clips (if matching TTS voice):** Generate fixed prompts once mastered at 48 kHz while keeping a consistent voice with ad-hoc typed replies
- [ ] **"Chime in" mic toggle:** `OP_CMD_MIC_MUTE` to briefly unmute the physical mic without ending screening
- [ ] **Ear-Peek audio polish:** Default to speaker on live listen (or evaluate `USAGE_MEDIA` local downlink playback if ColorOS routing keeps needing manual toggling)
- [ ] **Synthetic ring vibration check:** Verify/add vibration alongside the working synthetic ringtone on auto-screened calls
- [ ] **Non-root wedged-HAL recovery hint:** Surface a quick tip (Airplane Mode 5 s → OFF) if `AudioOut_4D` ever detaches

## Phase 3 — "Triage" Rebrand & Main-App UI Unification
*Keep `applicationId = "dev.afterbeep"` during iteration to avoid resetting permissions/data dirs; update visible brand & UI once Phases 1–2 are stable.*
- [ ] Rebrand visible `app_name` to **Triage**, update launcher icon, and rename dialer pill (`Triage` / `Screen call`)
- [ ] **Inbox → Triage Log:** Unify with Luma Veil obsidian-glass theme (`#0B0C10`, `#43E5A0` cleared, `#FF8A4C` screened/1600, `#FF5470` blocked/140), filter pills (`All`, `Screened`, `Voicemail`, `Blocked`), transcript preview, and inline stereo replay
- [ ] **Settings → Routing Tiers:** Group controls cleanly into *Ring Through*, *Screen Live*, and *Auto-Drop* instead of a flat toggle list, with a dedicated **Screening** menu (*Reply onset pad* / *Comfort noise floor* under *Advanced Audio*) and an optional **`FLAG_SECURE`** privacy toggle

## Phase 4 — Optional Cloud Intelligence (Strict Opt-In, Unknown/Spam Only)
*Keep Known contacts 100% local/on-device. Only add cloud modes behind explicit opt-in + user-supplied API key.*
- [ ] **Sharper live captions:** Optional `gemini-transcribe-live-1` WebSocket backend for noisy telephony audio & regional Indian languages (Hindi, Kannada, Telugu, Hinglish), plus optional on-device language selector
- [ ] **Dynamic quick-reply chips + Inbox TL;DR:** Optional `gemini-3.5-flash-lite` to mutate the 3 quick-reply chips mid-call and generate 1-line post-call summaries/tags
- [ ] **Autonomous AI Receptionist mode:** Optional `gemini-4-live` (`BidiGenerateContent`) handling unknown/spam calls end-to-end with `hangup()` and `ring_user_urgent()` tool calls

## Housekeeping
- [ ] Migrate deprecated GitHub Actions (`actions/checkout@v4`, `setup-java@v4`, `upload-artifact@v4`) to clear Node 20 deprecation warnings
