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

## Phase 2 — Live Voicemail, Per-Contact Greetings & Screening Inbox (Complete)
*Note: iOS-style Live Voicemail does not need a separate engine—persisting screened sessions (audio + transcript) into the Inbox unlocks it natively.*
- [x] **Dual-channel `StereoWave` recorder:** Record every screened call synced to the downlink capture clock (**Left = caller**, **Right = assistant uplink**, 16 kHz stereo PCM16, 3:1 anti-aliased downsampling, atomic `.tmp` writes) (`490d58a`, `db6db70`)
- [x] **Save screened calls to Inbox:** Persist both the stereo WAV and the live transcript with `Screened` / `Live VM` / `Voicemail` badges, stereo waveform, and collapsible transcript drawer (`490d58a`)
- [x] **"Take a message" / Live Voicemail mode:** One-tap chip that stays passive, keeps recording + live captions running, and saves as `live_voicemail` (`490d58a`)
- [x] **Per-contact & unknown-number greetings (opt-in):** Phone-number picker + manual entry, `contactClipsMetaJson`, `known_greeting.wav` / `unknown_greeting.wav` parity across live screening & offline voicemail, and `CallRouter` priority fix (`a5409e0`, `b8b35b5`, `94e4a4e`)
- [x] **Dead-air `SilenceMonitor`:** 3-frame PCM-energy VAD (10 s silence → 1× prompt; 6 s unanswered → auto-hangup; 6 s post-speech hangup in Live VM; paused 6 s while typing and during Chime-in) (`a5409e0`, `6103df0`, `c793c84`, `b9cc9eb`)
- [x] **"Chime in" mic toggle:** `OP_CMD_MIC_MUTE` switches to `MODE_IN_CALL` to unmute the physical mic without ending screening and flushes any playing greeting (`6103df0`, `b9cc9eb`)
- [x] **Synthetic ring + vibration:** Looping `USAGE_RINGTONE` vibration (`VIBRATE` permission) + `rt.volume = 1.0f` alongside synthetic ringtone on auto-screened calls (`6103df0`, `c793c84`)
- [x] **Non-root wedged-HAL recovery hint:** Airplane Mode 5 s → OFF tip under Engine card in Settings (`6103df0`)
- [ ] *Optional polish:* Pre-rendered 48 kHz fixed clips (matching TTS voice) and Ear-Peek default-speaker / `USAGE_MEDIA` evaluation

## Phase 3 — "Triage" Rebrand & Main-App UI Unification (Complete)
*Keep `applicationId = "dev.afterbeep"` during iteration to avoid resetting permissions/data dirs; update visible brand & UI once Phases 1–2 are stable.*
- [x] Rebrand visible `app_name` to **Triage**, update launcher icon to the **Triage Prism** mark (`ic_launcher_foreground.xml`), and keep the `"Screen call"` dialer pill (`0d81ba2`)
- [x] **Inbox → Triage Log:** Unify with Luma Veil obsidian-glass theme (`#0B0C10`, Mint cleared/healthy, Amber `1600`, Coral screened, Crimson blocked), `All` + `Filter` dropdown menu, Archive toggle, 1-line transcript snippets, scrubbable dual-channel `StereoWaveform`, `Speaker / Earpiece` toggle, and tap-to-copy transcripts (`0d81ba2`, `1bbf81c`)
- [x] **Settings → Rules:** Engine card demoted to **System & Security ›** (only conditional banner when offline/USB off), **Option A `Intercept`** tap-to-configure rows (`Answer after` + `Longest message` strictly inside the voicemail delay sheet), and **Screening & Audio ›** sub-screen (*Reply onset pad* / *Comfort noise floor* / *Block screenshots* under *Advanced Audio*) (`0d81ba2`, `1bbf81c`)
- [x] *Phase 3 follow-ups:* Re-skin `SetupScreen.kt` to obsidian glass, write JSON-only `source: "blocked"` stubs from `Engine.java` on `AUTO_DECLINE`, rename Quick Settings tile label (`Voicemail` → `Triage`), 1-tap `Allow` allowlist, complete **Triage** rebrand (`TriageApp` / `TriageTheme` / `triage-engine`), and **About & MIT License** (`3ee8e37`, `678c3ef`, `dc41335`)

## Phase 4 — Optional Cloud Intelligence (Strict Opt-In, Unknown/Spam Only)
*Keep Known contacts 100% local/on-device. Only add cloud modes behind explicit opt-in + user-supplied API key.*
- [x] **Dynamic quick-reply chips + Inbox TL;DR:** Encrypted BYO key (`CloudKeyStore`) + `gemini-3.5-flash-lite` REST client with `<untrusted_caller_speech>` delimiters, OTP/digit redaction, `Unknown callers only` risk sheet, and `Test key` auto-save (`e6f04ee`, `77d508b`) — verified on device
- [x] **OS-native offline multilingual STT + ICU romanization:** Android 14+ `en-IN`/`hi-IN`/`kn-IN`/`te-IN` detection with automatic `en-IN` fallback, `IndicTransliterator`, and `2.5 s` partial timeout (`60937e5`)
- [x] **Sharper live captions (`gemini-transcribe-live-1`):** Optional OkHttp WebSocket STT reusing `IndicTransliterator` with automatic fallback to local `LiveTranscriber`, 100 ms batching, binary `ByteString` frame support, and `cloud.log` (`1c9382e`, `6522757`, `9bb583f`) — *pending on-device test*
- [x] **Autonomous AI Receptionist mode (`gemini-4-live`):** Native audio `BidiGenerateContent` with `ring_user_urgent`, `take_message`, `hang_up(summary, category)`, continuous 2× upsampler, native barge-in, configurable `AI call limit` (`1–10 min`), whisper `sendGuidance()`, `toolCallCancellation`, 5-voice picker, 3-model selector with auto-fallback, editable opening turn, and auto language matching (`1c9382e`, `6522757`, `6725d91`, `9bb583f`, `2236903`, `bc5af3a`, `fbb09df`) — *verified live on device (`gemini-4-live` / `Charon`)*
- [ ] **Release hardening — non-overridable safety & tool footer:** Always append the untrusted-caller / no-OTP / tool-usage footer after custom `cloudAgentPrompt` / `cloudAgentKnownPrompt` so custom personas cannot accidentally drop safety rules or `ring_user_urgent` / `take_message` / `hang_up` semantics (intentionally deferred during prompt testing)
- [ ] **Outbound AI calls (Duplex-style):** User-initiated calls with a goal prompt (e.g., booking an appointment) reusing the SM8550 duplex bridge + `GeminiLiveAgentClient`

## Voicemail Call-Log Integration (Spec — Not Implemented)
- Investigate injecting saved Triage voicemails into Android's system Call Log (`content://com.android.voicemail/voicemail` via `ADD_VOICEMAIL` runtime permission or `CallLog.Calls.VOICEMAIL_TYPE = 4` via `uid 2000` daemon) so missed/voicemail entries show a voicemail badge in the stock ColorOS dialer.

## Housekeeping
- [ ] Migrate deprecated GitHub Actions (`actions/checkout@v4`, `setup-java@v4`, `upload-artifact@v4`) to clear Node 20 deprecation warnings
