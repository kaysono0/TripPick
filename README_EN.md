<div align="center">
  <img src="docs/media/app-icon.png" alt="TripPick Logo" width="112" height="112" />
  <h1>TripPick</h1>
  <p><strong>Keep the best shot from every travel burst. 100% on-device, zero uploads.</strong></p>
  <p>
    <a href="README.md">简体中文</a> ·
    <a href="README_EN.md"><strong>English</strong></a>
  </p>

  <p>
    <a href="https://github.com/kaysono0/TripPick/actions/workflows/ci.yml">
      <img src="https://github.com/kaysono0/TripPick/actions/workflows/ci.yml/badge.svg" alt="Android CI" />
    </a>
    <a href="https://github.com/kaysono0/TripPick/releases/latest">
      <img src="https://img.shields.io/github/v/release/kaysono0/TripPick?style=flat-square&color=0A665C&label=Download%20APK" alt="Download APK" />
    </a>
    <img src="https://img.shields.io/badge/Platform-Android%2011%2B%20(API%2030%2B)-0A665C?style=flat-square&logo=android&logoColor=white" alt="Android 11+" />
    <img src="https://img.shields.io/badge/Kotlin-2.0-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/UI-Jetpack%20Compose-4285F4?style=flat-square&logo=jetpackcompose&logoColor=white" alt="Jetpack Compose" />
    <img src="https://img.shields.io/badge/AI-100%25%20On--Device-D97706?style=flat-square" alt="On-Device AI" />
    <img src="https://img.shields.io/badge/License-Apache%202.0-1A1916?style=flat-square" alt="Apache 2.0" />
  </p>

  <p>
    <a href="#-why-trippick">Why TripPick</a> ·
    <a href="#-screenshots">Screenshots</a> ·
    <a href="#-on-device-ai-pipeline">On-Device AI</a> ·
    <a href="#-safety-first-deletion">Safety Protocol</a> ·
    <a href="#-quick-start">Build Locally</a>
  </p>
</div>

<br />

<div align="center">
  <img src="docs/media/demo-burst-pick.gif" alt="TripPick burst selection demo" width="840" />
</div>

---

## ✨ Why TripPick?

Every trip ends with hundreds of near-duplicate bursts: 11 takes of the same sunset, blinked portraits, motion-blurred street shots. Most photo cleaners ask you to **upload photos to the cloud**, **pay monthly subscriptions**, or **risk accidental deletion** with aggressive one-tap workflows.

**TripPick** focuses on one thing: helping you pick the best shot from every burst **completely on-device, free, and open source**.

| Aspect | Typical Photo Cleaners | **TripPick** |
| :--- | :--- | :--- |
| **Privacy** | Cloud uploads / account walls / telemetry | **100% on-device processing**, works in Airplane Mode |
| **Cost** | Subscriptions / daily photo limits | **Free & open source**, unlimited photos, no account |
| **Selection AI** | Basic hash dedup, misses blinks & blur | **Multi-stage on-device AI**: clustering + aesthetics + eye/blur gates |
| **Safety** | Immediate delete dialogs, breaks Live Photos | **In-app staging + OS confirmation**, protects Live Photos & RAW |
| **Design** | Utilitarian clutter | **Modern gallery UI**, 4 themes (including Darkroom), side-by-side zoom |

---

## 📱 Screenshots

<div align="center">
  <img src="docs/media/showcase-phones.png" alt="TripPick screenshots: Home, Similar Workspace, and Compare View" width="880" />
</div>

> *Note: The current UI is in Simplified Chinese; English UI localization is on the roadmap and contributions are welcome!*

- **Range-first Home**: Organize by last 7 days, this month, month picker, or custom date ranges.
- **Similar Photos Workspace**: Groups bursts automatically, highlights the best pick with an **amber-gold frame & badge**, dims candidate discards gently, and lets you review groups progressively while analysis is still running.
- **Zoom & Side-by-Side Compare**: Pinch-to-zoom, swipe-up full-group filmstrip, and dual-photo comparison for sharp detail checks.
- **Four Modern Themes**: Warm Modern (default), Follow System, Minimal Light, and Darkroom.

---

## 🧠 On-Device AI Pipeline

All inference and image preprocessing run locally via **LiteRT**, **MediaPipe Tasks Vision**, and a **LittleCMS native library**:

```mermaid
flowchart LR
    A["MediaStore Index<br/>Live Photo & RAW Guard"] --> B["1024px Shared Decode<br/>LittleCMS sRGB Alignment"]
    B --> C["MobileNetV3-Large<br/>1280-d Visual Clustering"]
    C --> D["Similar Photo Groups"]
    D --> E["NIMA Full-Res Strip Sampling<br/>Aesthetic Scoring"]
    D --> F["BlazeFace Full-Range<br/>+ Face Landmarker<br/>Eye-State & Face Sharpness"]
    E --> G["Intra-Group Multi-Signal Ranking<br/>Hard Gates for Blinks & Blur"]
    F --> G
    G --> H["★ Best Pick Highlight<br/>Never Auto-Deleted"]
```

For model details, signal fusion, and memory budgets, see [docs/ALGORITHM.md](docs/ALGORITHM.md) and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

---

## 🛡️ Safety-First Deletion

In TripPick, **an AI recommendation never equals deletion permission**:

1. **Three-stage flow**: `Review similar groups` → `Stage into in-app Pending Deletion` → `Explicit review + Android system delete dialog`.
2. **Originals stay untouched**: Staging only records an in-app flag—no hidden moves, no auto-expiry, and uninstalling the app never deletes your gallery photos.
3. **Keep multiple shots**: User "Keep" choices are never overwritten by re-analysis.
4. **Format protection**: Unverified Live Photos (including paired `mp4` motion videos), RAW, and composite formats are automatically locked against accidental deletion.

Read our full privacy commitment in [PRIVACY.md](PRIVACY.md).

---

## 🚀 Quick Start

### Download APK

Want to try it right away? Grab the latest `arm64-v8a` APK (with `SHA256SUMS.txt`) from [GitHub Releases](https://github.com/kaysono0/TripPick/releases/latest).

### Prerequisites

- Android Studio Ladybug / Meerkat or newer
- **JDK 17**
- Android SDK **API 35** (`minSdk 30` / Android 11+, `arm64-v8a`)

### Zero-Key Local Build

Open-source builds require **no API keys, signing keys, or backend services**:

```bash
git clone https://github.com/kaysono0/TripPick.git
cd TripPick

# Optional: inspect optional local properties (all blank = 100% offline build)
cp local.properties.example local.properties

# Run JVM unit tests and build the Debug APK
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

See [docs/BUILD.md](docs/BUILD.md) for release signing, reproducing `liblargenative.so` from source, and model checksums.

---

## 🤝 Contributing & License

Issues (especially device compatibility reports for Live Photos and MediaStore deletion) and Pull Requests are very welcome! See [CONTRIBUTING.md](CONTRIBUTING.md).

- Licensed under the **[Apache License 2.0](LICENSE)**.
- Third-party libraries, icons, and on-device model provenance are documented in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).

<div align="center">
  <br />
  <sub>If TripPick saves you time sorting travel photos, consider giving it a ⭐ <strong>Star</strong>!</sub>
</div>
