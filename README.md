<p align="center">
  <img src="docs/assets/logo.svg" width="112" alt="Triage logo"/>
</p>

<h1 align="center">Triage</h1>

<p align="center">
  <b>Rootless on-device call screening, live captions, and voicemail for Android.</b><br/>
  Screen unknown calls silently in real time, answer with natural voice replies or an optional AI receptionist,
  and keep stereo recordings + transcripts in a clean obsidian-glass inbox — no carrier voicemail, no root, no default-dialer swap.
</p>

<p align="center">
  <img alt="Android 13+" src="https://img.shields.io/badge/Android-13%2B-43E5A0">
  <img alt="No root" src="https://img.shields.io/badge/root-not%20needed-0B0C10">
  <img alt="Non-default dialer" src="https://img.shields.io/badge/ROLE__DIALER-not%20needed-0B0C10">
  <a href="LICENSE"><img alt="License: MIT" src="https://img.shields.io/badge/license-MIT-F5B041"></a>
</p>

---

## What Triage does

Android doesn't let normal apps inject audio into an active phone call, so call screening is usually locked to Pixel phones or carrier/cloud relays. **Triage** solves that without root or replacing your dialer — by running a small self-paired `uid 2000` helper process on your phone.

### Core (100% local by default)
- **Live call screening:** Answer calls into a quiet screening sheet (**Luma Veil** UI) with live captions, quick-reply chips, custom typed replies, **Ear-Peek** (listen in with mic muted), **Chime in** (unmute mic mid-call), **Answer Live** takeover, and **Hang Up**.
- **Lock-screen & unlocked "Screen call" pill:** Minimal `TYPE_ACCESSIBILITY_OVERLAY` floating button (zero event snooping, zero content scraping) that hands straight into the screening screen.
- **Unified voicemail & screening inbox (`Triage`):** Dual-channel **16 kHz stereo WAV** recordings (**Left = caller**, **Right = you/assistant**), scrubbable `StereoWaveform`, `Speaker / Earpiece` toggle, `1× / 1.5× / 2×` speed, Archive toggle, `All` + `Filter` dropdown, and tap-to-copy transcripts.
- **Per-contact & group greetings (`Voices`):** Record, import WAV, or TTS-generate custom greetings for specific contacts, unknown callers, or saved contacts — shared across live screening and offline voicemail.
- **Android 14+ offline multilingual STT:** Built-in `en-IN`, `hi-IN`, `kn-IN`, `te-IN` detection with automatic offline fallback to `en-IN` if a pack is missing, plus zero-dependency **ICU romanization** (`namaste` instead of doubled scripts).
- **India TRAI routing (strict opt-in):** Auto-decline `140-` telemarketing (writes metadata-only **Blocked** stubs with 1-tap **Allow**) and tag `1600-` bank/service calls.
- **Dead-air & synthetic ring:** Optional `SilenceMonitor` dead-air prompt/hangup and local ring + vibration when a real human speaks on auto-screened calls.

### Optional Cloud Intelligence (strict opt-in, BYO Gemini API key)
All cloud features are **OFF by default**, store your API key encrypted in **Android KeyStore (`AES/GCM/NoPadding`)**, pass it exclusively via the `x-goog-api-key` header, and keep **saved contacts 100% local** unless you explicitly confirm the risk sheet under **Advanced**.

- **Dynamic quick-reply chips & post-call 1-line TL;DR (`gemini-3.5-flash-lite`):** Context-aware replies (with **Take a message** pinned), 4+ digit/OTP redaction, prompt-injection delimiters (`<untrusted_caller_speech>`), and whitelisted category tags (`Delivery`, `Bank`, `Appointment`, `Spam`, `Personal`, `Other`).
- **Live cloud captions (`gemini-transcribe-live-1`):** Optional OkHttp WebSocket STT for noisy telephony and Hinglish code-switching, with automatic fallback to local `SpeechRecognizer` on any error or `429`.
- **Autonomous AI receptionist (`gemini-4-live`):** Native bidirectional audio over `BidiGenerateContent` with `ring_user_urgent(reason)`, `take_message()`, `hang_up(summary, category)`, continuous 2× upsampling, native barge-in, **mid-call whisper guidance**, 75 s session cap, `toolCallCancellation`, and a 5-voice selector (**Kore · Puck · Aoede · Charon · Fenrir**).

---

## How it works

Ordinary apps cannot access `CALL_AUDIO_INTERCEPTION`, `CAPTURE_AUDIO_OUTPUT`, or `MODIFY_PHONE_STATE`. The ADB **shell user (`uid 2000`)** can. Triage splits into two pieces:

```text
┌────────────────────────────────┐        TCP bridge + files         ┌──────────────────────────────────┐
│  Triage app                    │ ──────── config.json ───────────▶ │  triage-engine (uid 2000)        │
│  Triage · Voices · Rules       │ ◀─────── status.json heartbeat ── │  started via self-paired ADB     │
│  ScreeningActivity · Luma Veil │ ◀──────▶ 16 kHz RX / 48 kHz TX ── │  DuplexAudioSession + CallRouter │
│  StereoWave · Optional Gemini  │ ◀─────── inbox/*.wav + *.json ─── │  prompt guard + port rotation    │
└────────────────────────────────┘                                   └──────────────────────────────────┘
```

1. **One-time pairing:** The app pairs directly with your phone's own **Wireless debugging** (no PC required).
2. **Engine launch:** It launches `triage-engine` detached as `uid 2000`, moves ADB to a private random port, and provisions overlay / battery / accessibility permissions append-only (preserving existing services).
3. **Full-duplex audio:** Incoming calls route through `CallRouter` (allowlist → `140-` auto-decline → per-contact / group rules → voicemail fallback). During screening, `DuplexAudioSession` captures `16 kHz` `VOICE_DOWNLINK` RX and plays `48 kHz` stereo `incall_music_uplink` TX with a `TYPE_TELEPHONY` route watchdog and `OP_UPLINK_DRAINED` echo gate.

See [ADR 0001](docs/decisions/0001-route-4-shell-helper.md) and [ADR 0002](docs/decisions/0002-sm8550-phase1-screening-stack.md) for the full technical deep-dive.

---

## Requirements & Compatibility

| | |
|---|---|
| Android | **13+** (14+ for offline multilingual language detection) |
| Root / PC | **Not needed** |
| Tested on | **OnePlus 11 (CPH2447 · SM8550)**, ColorOS / OxygenOS 17 (Android 17) |
| Upstream tested on | OnePlus 13s, OxygenOS 16 (Android 16) |
| Likely compatible | Other OnePlus / OPPO / realme devices sharing the OPLUS audio stack |

> ⚠️ Caller earpiece silencing uses OPLUS-specific audio parameters. Always run a quick test call first on a new device.
> If screened audio ever sounds silent or distorted on Qualcomm AudioReach, toggle **Airplane Mode ON for 5 s → OFF** to reset the modem audio session.

---

## Quick Setup

1. Install the APK (from GitHub Actions artifacts or Releases).
2. Enable **Developer options** (*Settings → About device → Version → tap Build number 7×*).
3. Complete the 4-step **Triage** onboarding:
   - Allow **Notifications & Contacts** (plus **Microphone** when enabling live screening).
   - Pair with **Wireless debugging → Pair device with pairing code**.
   - Turn on **USB debugging** (no cable needed — keeps `triage-engine` alive off Wi-Fi).
   - Tap **Start engine**.
4. *(Optional)* Add the **Triage** Quick Settings tile under **Rules → System & Security › Quick Settings tile**.
5. *(Optional)* Enable **Rules → Screening & Audio → Cloud Intelligence (Opt-In)**, paste your Gemini API key, and tap **Test key** (auto-saves on HTTP 200).

> **Note:** During iteration, `applicationId` remains `dev.afterbeep` and preferences remain in `"afterbeep"` so upgrades install in place without wiping pairing, permissions, or saved messages.

---

## Security & Privacy

- **Trusted keys only:** Generates a local RSA keypair on first run; rejects unknown `"Allow debugging?"` prompts automatically when lock mode is enabled.
- **Random loopback port:** Rotates `adbd` TCP listener to a random port (`20000–60000`) when idle; app traffic never leaves `127.0.0.1` unless you opt into Cloud Intelligence.
- **BYO key protection:** Gemini API key is encrypted with Android KeyStore (`triage_gemini_key`), never written to `config.json` or logs, and sent only via the `x-goog-api-key` header.
- **Prompt-injection hardening:** Caller text is wrapped in `<untrusted_caller_speech>` tags; digits/OTPs are stripped or rejected; `hang_up` / `ring_user_urgent` have strict session and 1× caps.
- See [SECURITY.md](SECURITY.md) for reporting vulnerabilities.

---

## Troubleshooting

Logs live in `Android/data/dev.afterbeep/files/`:

| File | Contents |
|---|---|
| `startup.log` | Pairing / launch attempts, Wi-Fi & USB debugging state, port rotation |
| `engine.log` | Masked call routing decisions, `UplinkRoute` gate, `OP_UPLINK_DRAINED`, mic/mode transitions |
| `cloud.log` | Key-free, transcript-free WebSocket diagnostics (64 KB cap) |

---

## Building from source

```bash
git clone https://github.com/DroidThug/triage.git && cd triage
./gradlew :app:assembleDebug
```

Requires **JDK 17+** and Android SDK platform **`android-37.2`**. CI builds run on GitHub Actions (`Build` workflow).

```text
app/src/main/java/dev/afterbeep/
├── TriageApp.kt                   # Application class & notification channels
├── engine/
│   ├── Engine.java                # uid 2000 daemon: answer, mute, route, record, blocked stubs
│   ├── EngineController.kt        # ADB pairing, launch, provisioning, port rotation
│   ├── StatusService.kt           # Always-on status notification
│   ├── VoicemailTile.kt           # Quick Settings tile ("Triage")
│   ├── bridge/                    # DuplexAudioSession (48 kHz stereo), BridgeServer/Client, AudioRouter
│   └── routing/CallRouter.kt      # Deterministic routing (allowlist, TRAI 140/1600, clips, groups)
├── screening/
│   ├── ScreeningCoordinator.kt    # Orchestrates calls, chips, barge-in, cloud sockets, teardown
│   ├── LiveTranscriber.kt         # Android 13+/14+ offline SpeechRecognizer + fallback
│   ├── IndicTransliterator.kt     # Offline ICU Any-Latin romanizer
│   ├── QuickReplyEngine.kt        # TTS/WAV mastering + continuous 2x live 24k→48k upsampler
│   ├── StereoWaveRecorder.kt      # Downlink-clocked 16 kHz stereo WAV writer
│   └── SilenceMonitor.kt          # 3-frame PCM-energy dead-air VAD
├── cloud/
│   ├── CloudKeyStore.kt           # Android KeyStore AES/GCM API key vault
│   ├── GeminiTextClient.kt        # gemini-3.5-flash-lite chips & TL;DR REST client
│   ├── GeminiLiveSttClient.kt     # gemini-transcribe-live-1 OkHttp WebSocket STT
│   └── GeminiLiveAgentClient.kt   # gemini-4-live autonomous receptionist + tools + whisper
├── audio/                         # GreetingManager, Player (earpiece/speaker), AudioImporter
├── data/                          # SettingsStore, VoicemailRepository
└── ui/                            # Compose obsidian-glass UI (Triage, Voices, Rules, Setup, Luma Veil)
docs/decisions/                    # ADRs (0001, 0002)
ROADMAP.md                         # Phase-by-phase build log & invariants
```

---

## Roadmap

See [ROADMAP.md](ROADMAP.md) for the full phase breakdown and non-negotiable invariants.

---

## Upstream Attribution & License

**Triage** is a derivative work based on [Afterbeep](https://github.com/agarwalvivek29/afterbeep) by **Vivek Agarwal**.

Licensed under the [MIT License](LICENSE):
- Copyright (c) 2026 **Sai Vishal (DroidThug)**
- Copyright (c) 2026 **Vivek Agarwal** (original Afterbeep)

Full upstream and library notices are listed in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) and inside the app under **Rules → System & Security › About & License**.
