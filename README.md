# Jarvis Assistant — Offline Edge AI Voice & System Automation

[![Kotlin](https://img.shields.io/badge/Language-Kotlin-7F52FF.svg?style=for-the-badge&logo=kotlin&logoColor=white)](https://kotlinlang.org/)
[![Android](https://img.shields.io/badge/Platform-Android_10%2B_(API_29%2B)-3DDC84.svg?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com/)
[![Sherpa-ONNX](https://img.shields.io/badge/Edge_AI-Sherpa--ONNX_Zipformer%20%2B%20Silero_VAD-009688.svg?style=for-the-badge)](https://github.com/k2-fsa/sherpa-onnx)
[![100% On-Device](https://img.shields.io/badge/Privacy-100%25_Offline_%26_Keyless-00C853.svg?style=for-the-badge)](#privacy--security)
[![License](https://img.shields.io/badge/License-MIT-blue.svg?style=for-the-badge)](LICENSE)

A privacy-first, 100% offline **Edge AI Voice Assistant** for Android engineered with **Sherpa-ONNX** (`Silero VAD` + `Zipformer-VI 30M int8` + BPE Hotword Biasing). Built to run persistently in the background without cloud speech APIs or third-party license keys, **Jarvis Assistant** supports natural Vietnamese voice commands—including soft speech and whispers—to trigger system-level lockscreen overlays, remote PC lockdown sequences, and smart multilingual notification vocalization.

---

## Key Highlights

* **Zero API Keys, 100% On-Device:** Powered entirely by local ONNX models (`silero_vad.onnx` and `sherpa-onnx-zipformer-vi-30M-int8-2026-02-09`) running natively on `arm64-v8a` via JNI. No external speech servers or subscription keys required.
* **Whisper-Ready Audio Pipeline:** Eliminates hardware/OEM noise-gate suppression and intra-word gain pumping through DC-offset removal, peak-safe constant VAD pre-amplification, uniform utterance normalization, and continuous `AudioRecord` ring-buffer draining during TTS playback.
* **Hotword-Biased Vietnamese Recognition (`modified_beam_search`):** Uses `bpe.vocab` and `hotwords.txt` contextual biasing to steer decoding toward configured multi-word commands, reducing false activations from casual conversation.
* **System-Level Lockscreen Overlays:** Integrates `AccessibilityService` and `WindowManager` (`TYPE_ACCESSIBILITY_OVERLAY`) to render full-screen emergency lockdown panels and a 60-second auto-timeout front illumination matrix above the lockscreen.
* **Remote PC Lockdown Execution:** Dispatches authenticated HTTP commands (`x-token`) to remote desktop endpoints (e.g., over Ngrok) for synchronized phone + PC blackout workflows.
* **Smart Hybrid Notification Reader:** Uses `NotificationListenerService` to filter Zalo, Messenger, and Gmail alerts, detect Vietnamese diacritics, map contact aliases, and vocalize messages using hybrid English-Vietnamese `TextToSpeech` (`SSML`).
* **Real-Time On-Device Diagnostics:** `MainActivity` displays live engine state, mic RMS, active gain, Silero VAD speech state, and decoded transcripts for rapid threshold tuning on physical devices.

---

## System Architecture

```mermaid
flowchart TD
    A["Microphone PCM (16kHz Mono)"] --> B["SherpaVoiceEngine (AudioRecord Loop)"]
    B -->|"TTS Active / Cooldown"| C["Drain & Discard Frame (Prevent Echo)"]
    B -->|"Listening"| D["DC Removal + Peak-Safe VAD Gain (2.5x)"]
    D --> E{"Silero VAD (silero_vad.onnx)"}
    E -->|"Speech Segment Popped"| F["Uniform Utterance Normalization + Silence Pad"]
    F --> G["Zipformer-VI 30M int8 (modified_beam_search + hotwords.txt)"]
    G --> H["VoiceCommandParser (Multi-Word Diacritic-Tolerant Match)"]

    H -->|"time"| I["JarvisVoice TTS (Current Time)"]
    H -->|"light"| J["Front Light Overlay (60s Auto-Timeout)"]
    H -->|"lock_screen"| K["AccessibilityService Global Lock"]
    H -->|"override / trigger_relax"| L["Focus / Relax Timers (5m / 10m)"]
    H -->|"lockdown"| M["Phone Blackout Overlay + Remote PC HTTP Worker"]
    H -->|"trigger_assistant"| N["System Google Assistant Intent"]

    O["NotificationListenerService"] -->|"Zalo / Messenger / Gmail"| P["Diacritic & Contact Mapper"]
    P --> I
```

---

## Voice Commands

All commands use **distinct 4–6 word Vietnamese phrases** matched through `VoiceCommandParser` (diacritic-tolerant across full word sets) and boosted via `hotwords.txt` so casual single words do not trigger actions accidentally.

| Intent | Recommended Phrase | Supported Variants | Action |
| :--- | :--- | :--- | :--- |
| `time` | **Kiểm tra đồng hồ** | `Xem giờ hiện tại`, `Bây giờ mấy giờ rồi` | Speaks current time and day via TTS |
| `light` | **Chế độ chiếu sáng** | `Bật công tắc đèn`, `Đóng/tắt công tắc đèn` | Toggles full-brightness front overlay (60s safety timeout) |
| `lock_screen` | **Chế độ ngủ đông** | `Đóng màn hình lại`, `Tắt màn hình đi` | Immediately locks the device screen |
| `override` | **Bật chế độ tập trung** | `Vào chế độ tập trung` | Starts a 5-minute focus sprint timer |
| `trigger_relax` | **Bật chế độ nghỉ ngơi** | `Chế độ giải lao`, `Vào chế độ nghỉ` | Starts a 10-minute relaxation timer |
| `lockdown` | **Kích hoạt giao thức bảo mật** | `Kích hoạt chế độ cách ly`, `Kích hoạt giao thức khẩn cấp / phong tỏa` | Locks phone with 10-minute `PNM` blackout overlay & triggers remote PC blackout |
| `trigger_assistant` | **Mở trợ lý ảo** | `Mở trợ lý Google`, `Gọi trợ lý Google` | Launches system voice assistant (`ACTION_VOICE_COMMAND`) |

---

## Tech Stack

* **Language:** Kotlin (JVM 17)
* **Android Platform:** `minSdk = 29` (Android 10+), `targetSdk = 34`, `compileSdk = 35`
* **Edge AI Runtime & Models:**
  * `sherpa-onnx-1.12.20.aar` (`arm64-v8a` native JNI libraries)
  * `silero_vad.onnx` (Continuous Voice Activity Detection)
  * `sherpa-onnx-zipformer-vi-30M-int8-2026-02-09` (`encoder.int8.onnx`, `decoder.onnx`, `joiner.int8.onnx`, `tokens.txt`, `bpe.vocab`, `hotwords.txt`)
* **Android Framework APIs:** `AccessibilityService`, `NotificationListenerService`, `ForegroundService` (`microphone`), `WindowManager`, `AudioRecord`, `TextToSpeech` (SSML), `PowerManager.WakeLock`

---

## Project Structure

```text
app/src/
├── libs/
│   └── sherpa-onnx-1.12.20.aar
└── main/
    ├── assets/
    │   ├── silero_vad.onnx
    │   └── sherpa-onnx-zipformer-vi-30M-int8-2026-02-09/
    │       ├── encoder.int8.onnx
    │       ├── decoder.onnx
    │       ├── joiner.int8.onnx
    │       ├── tokens.txt
    │       ├── bpe.vocab
    │       └── hotwords.txt
    └── java/com/example/trolyao/
        ├── AssistantService.kt       # Accessibility & foreground daemon, overlays, timers, PC worker
        ├── SherpaVoiceEngine.kt      # AudioRecord capture, whisper normalization, VAD + Zipformer ASR
        ├── VoiceCommandParser.kt     # Multi-word Vietnamese intent matcher
        ├── JarvisVoice.kt            # Hybrid EN/VI SSML TextToSpeech manager & echo-guard state
        ├── NotificationService.kt    # Smart notification filter & entity mapper
        ├── MainActivity.kt           # Permission initializer & live mic/VAD/transcript monitor
        ├── LauncherActivity.kt
        └── MainApplication.kt
```

---

## Getting Started

### Prerequisites
1. **Android Studio** (or JDK 17 + Android SDK Platform 35)
2. Physical Android device running **Android 10+ (API 29+)** with **`arm64-v8a`** ABI and **USB Debugging** enabled

### Build & Install

1. **Clone the repository:**
   ```bash
   git clone https://github.com/tiendat2k6/Offline-Voice-Assistant.git
   cd Offline-Voice-Assistant
   ```

2. **(Optional) Configure Remote PC Lockdown Endpoint:**
   Update `PC_COMMAND_URL` and `AUTH_TOKEN` inside [`AssistantService.kt`](app/src/main/java/com/example/trolyao/AssistantService.kt) if you want `lockdown` to call your desktop endpoint.

3. **Run unit tests and build/install the debug APK:**
   ```bash
   ./gradlew testDebugUnitTest installDebug
   ```

4. **Grant Runtime & System Permissions on Device:**
   Open **Jarvis**, tap **INITIALIZE PERMISSIONS**, then grant:
   * **Microphone** & **Notifications**
   * **Display over other apps**
   * **Accessibility Service** (enable *Jarvis* via **ACCESSIBILITY INTERFACE**)
   * **Notification Access** (Settings → Special app access → Notification access → *Jarvis*)
   * *(Recommended on MIUI / ColorOS)* Set battery saver to **No restrictions** so background listening is not killed.

### Live Logcat Debugging

```bash
adb logcat -s JARVIS_SHERPA JARVIS_DEBUG JARVIS
```

---

## Privacy & Security

* **Zero Cloud Audio Streaming:** Voice capture, VAD gating, and speech-to-text decoding execute strictly on-device inside local native binaries.
* **No Embedded Secrets:** Remote endpoint URLs and tokens in source code are sanitized placeholders; `local.properties` is excluded from Git.

---

## License

This project is licensed under the MIT License — see the [LICENSE](LICENSE) file for details.

## Author

**Tien Dat**
* **Portfolio / Contact:** `phantiendat23022006@gmail.com` · [LinkedIn](https://www.linkedin.com/in/phan-tiến-đạt-269a4436a)
* **GitHub:** [@tiendat2k6](https://github.com/tiendat2k6)
