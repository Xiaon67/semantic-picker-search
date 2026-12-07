<div align="center">

<img src="docs/assets/hero-banner.svg" alt="Semantic Picker Search Hero Banner" width="100%"/>

<br/><br/>

[![Showcase Site](https://img.shields.io/badge/Live_Showcase-Custom_CSS_Page-10b981?style=for-the-badge&logo=googlechrome&logoColor=white)](https://xiaon67.github.io/semantic-picker-search/)
[![Download Universal APK](https://img.shields.io/badge/Download_APK-v1.1.0_(280.5_MiB)-059669?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Xiaon67/semantic-picker-search/releases/latest)
[![Previous Lighter App](https://img.shields.io/badge/Lighter_Version-Offline_Picker_Search-3b82f6?style=for-the-badge&logo=github&logoColor=white)](https://github.com/Xiaon67/offline-picker-search)
[![License: MIT](https://img.shields.io/badge/License-MIT-fde047?style=for-the-badge)](LICENSE)

<br/>

**Natural-language MobileCLIP-S0 visual search + ML Kit OCR directly inside the native Android System Photo Picker** — *100% offline, zero gallery duplicates, Jetpack Compose Material 3 UI.*

</div>

---

## Live Screenshots

<div align="center">

| Indexing Progress (`4.1–4.4/s`) | Natural-Language Search (`"yellow scooter"`) | Native System Photo Picker | Android Cloud Media Settings |
| :---: | :---: | :---: | :---: |
| <img src="docs/assets/screen-index.png" width="210" alt="Indexing Progress UI"/> | <img src="docs/assets/screen-search.png" width="210" alt="In-app Semantic Search"/> | <img src="docs/assets/screen-system-picker.png" width="210" alt="System Photo Picker Results"/> | <img src="docs/assets/screen-cloud-settings.png" width="210" alt="Cloud Media Settings"/> |

</div>

---

## Measured Results & Footprint

<div align="center">
  <img src="docs/assets/benchmarks-chart.svg" alt="Measured Telemetry and Package Footprint Chart" width="100%"/>
</div>

---

## Hybrid Architecture

<div align="center">
  <img src="docs/assets/architecture-flow.svg" alt="Semantic Picker Search Hybrid Architecture Flow" width="100%"/>
</div>

---

## Why I Built This

On several Android 13–16 devices (including Xiaomi HyperOS), the modern Android Photo Picker (`com.google.android.photopicker`) has two frustrating gaps:

1. **Photo Picker Settings crash & missing search:** Many OEM builds ship with `mediaprovider/allowed_cloud_providers` set to empty (`""`). `MediaProviderGoogle` then disables `PhotoPickerSettingsActivity` while `com.google.android.photopicker` still shows **⋮ → Settings**, crashing with `ActivityNotFoundException` (`android.provider.action.PICK_IMAGES_SETTINGS`).
2. **No offline natural-language search in the System Photo Picker:** Local search (`DefaultSearchMediaService`) requires an OEM-overlaid system service (and is gated to `SDK_INT >= 37` in `MediaProviderGoogle`), while Google Photos relies on cloud backups and server-side flags.

Building on **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)**, **Semantic Picker Search** upgrades local indexing from fixed ML Kit object labels to **MobileCLIP-S0** vision + text embeddings combined with **ML Kit OCR**:
- Encodes each photo locally into a 512-dimensional L2-normalized embedding (quantized to INT8 `512 B/image` for a compact ~6.6 MiB RAM `VectorIndex` cache on 13,220 photos) alongside OCR text in SQLite WAL + FTS4.
- Uses **FP32 `vision_model.onnx`** (`43.4 MiB`) to prevent FP16 numerical overflow (`NaN`) alongside **FP16 `text_model_fp16.onnx`** (`81.0 MiB`) and the CLIP BPE tokenizer.
- Implements `android.content.action.CLOUD_MEDIA_PROVIDER` with an empty `onQueryMedia()` cursor (zero duplicates) and returns matching `MEDIA_STORE_URI` rows in `onSearchMedia()` right inside the System Photo Picker across every app.

---

## Semantic vs. Offline Picker Search (Side-by-Side)

| App | Visual Engine | Package ID | Universal APK Size | Best For |
| :--- | :--- | :--- | :---: | :--- |
| **Semantic Picker Search** *(this repo)* | **MobileCLIP-S0 ONNX** (free-form NLP) + ML Kit OCR | `com.khronos.semanticpickersearch` | **280.5 MiB** | Describing scenes (`"yellow scooter"`, `"handwritten notes"`) + OCR |
| **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)** *(previous app)* | **ML Kit Labels (400+)** + ML Kit OCR | `com.khronos.pickersearch` | **128.6 MiB** | Smaller APK footprint, fast OCR + standard object tags |

*Both apps use distinct package IDs, icons, and databases, so you can install both side by side and switch anytime in Android's **Cloud media settings**.*

---

## How to Use It

1. **Install & Index:** Download `SemanticPickerSearch-v1.1.0-universal.apk` from [Releases](../../releases), grant Photo Access, and tap **Start Index**. Keep **Auto-index new images** enabled so new photos & screenshots encode automatically via `WorkManager` `ContentUriTrigger`. *(Upgrading from v1.0.0 preserves your existing vector index; tap **Boost Meme OCR (Keep Vectors)** to re-scan memes at 1280px without re-encoding vectors.)*
2. **One-Time ADB Allowlist Setup:** Connect USB Debugging and run:
   ```bash
   adb shell device_config put mediaprovider cloud_media_feature_enabled true
   adb shell device_config put mediaprovider allowed_cloud_providers com.khronos.semanticpickersearch,com.khronos.pickersearch,com.google.android.apps.photos
   ```
   *(If GMS resets flags on your ROM, lock overrides with `adb shell cmd device_config set_sync_disabled_for_tests persistent`, and restart MediaProvider once with `adb shell am force-stop com.google.android.providers.media.module` if the newly installed provider does not immediately show in Settings.)*
3. **Select Provider & Search:** Tap **Open Cloud Media Settings** inside the app (or **⋮ → Settings** in the Photo Picker), pick **Semantic Picker Search**, and search inside any app's System Photo Picker.

---

<details>
<summary><strong>Build from Source &amp; Tech Stack</strong></summary>

### Prerequisites
- JDK 17
- Android SDK (`compileSdk 36`, `minSdk 33`)

```bash
git clone https://github.com/Xiaon67/semantic-picker-search.git
cd semantic-picker-search
./gradlew assembleRelease
```

### Stack
- **UI:** Kotlin, Jetpack Compose, Material 3, Coil
- **Vision & Text Embeddings:** `Xenova/mobileclip_s0` via Microsoft ONNX Runtime Android (`1.20.0`)
- **OCR & Full-Text Search:** Google ML Kit Text Recognition (`16.0.1`), SQLite WAL + FTS4 (`unicode61`)
- **Background Indexing:** AndroidX WorkManager (`ContentUriTrigger` + Foreground Service + single-flight `Mutex`)
- **System Integration:** `android.provider.CloudMediaProvider`

</details>

## License
[MIT](LICENSE)
