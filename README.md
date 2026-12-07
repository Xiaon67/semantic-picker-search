# Semantic Picker Search

**On-device natural-language visual + OCR search inside the native Android System Photo Picker** — powered by **MobileCLIP-S0 (ONNX Runtime)**, **ML Kit Text Recognition**, **SQLite FTS4**, **WorkManager**, **Jetpack Compose (Material 3)**, and Android's `CloudMediaProvider` API.

> **Looking for the lighter previous version?** Check out **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)** (`com.khronos.pickersearch`), the smaller ML Kit Image Labeling + OCR sibling app that indexes faster with a smaller footprint. Both apps use separate package IDs and launcher icons, so you can install them side by side.

---

## Why I Built This

On several Android 13–16 devices (including Xiaomi HyperOS), the modern Android Photo Picker (`com.google.android.photopicker`) has two frustrating gaps:

1. **Photo Picker Settings crash & missing search:** Many OEM builds ship with `mediaprovider/allowed_cloud_providers` set to empty (`""`). `MediaProviderGoogle` then disables `PhotoPickerSettingsActivity` while `com.google.android.photopicker` still shows **⋮ → Settings**, crashing with `ActivityNotFoundException` (`android.provider.action.PICK_IMAGES_SETTINGS`).
2. **No offline natural-language search in the System Photo Picker:** On-device local search (`DefaultSearchMediaService`) requires an OEM-overlaid system service (and is gated to `SDK_INT >= 37` in `MediaProviderGoogle`), while Google Photos relies on cloud backups and server-side flags.

Building on **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)**, **Semantic Picker Search** upgrades local indexing from fixed 400-class Image Labeling to **MobileCLIP-S0** vision + text embeddings combined with **ML Kit OCR**:
- Encodes each local photo locally into a 512-dimensional L2-normalized embedding (quantized to INT8 for compact storage) alongside OCR text in SQLite + FTS4.
- Encodes natural-language queries on-device using the CLIP BPE tokenizer + MobileCLIP-S0 text encoder and ranks matches by hybrid cosine similarity + FTS4 OCR relevance.
- Advertises `Capabilities.setSearchEnabled(true)` through `android.content.action.CLOUD_MEDIA_PROVIDER` with an empty `onQueryMedia()` cursor so local gallery items are **never duplicated**, and returns matching `MEDIA_STORE_URI` rows in `onSearchMedia()` right inside the System Photo Picker across any app.

---

## Which Version Should You Choose?

| App | Search Engine | Package ID | Universal APK Size |
| :--- | :--- | :--- | :--- |
| **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)** *(previous lighter app)* | ML Kit Image Labeling + ML Kit OCR | `com.khronos.pickersearch` | ~129 MB |
| **Semantic Picker Search** *(this app)* | **MobileCLIP-S0 (Vision + Text)** + ML Kit OCR | `com.khronos.semanticpickersearch` | ~280 MB |

---

## Features

- **Native System Photo Picker Integration:** Search using free-form descriptions (`"yellow scooter"`, `"handwritten notes"`, `"person smiling"`, `"receipt"`) directly inside Android's System Photo Picker.
- **100% On-Device Hybrid Search (`MobileCLIP-S0` + `OCR`):**
  - **MobileCLIP-S0 ONNX Runtime:** FP32 vision encoder (`vision_model.onnx`) + FP16 text encoder (`text_model_fp16.onnx`) + CLIP BPE tokenizer (`tokenizer.json`), quantized to INT8 512-dim vectors in an in-memory flat `VectorIndex` cache.
  - **ML Kit Text Recognition (`16.0.1`) + SQLite FTS4:** Full-text prefix & substring search for words inside screenshots, documents, signs, and receipts.
  - Three search modes in-app: **Hybrid (Visual + Text)**, **Visual Meaning**, and **Text (OCR Only)**.
- **Fast Single-Flight Background Indexer:**
  - Parallel worker pool (`SemanticIndexer`) using `ContentResolver.loadThumbnail()` hardware subsampling (`768x768`) with scaled EXIF-upright fallback.
  - Process-wide `Mutex` guard across manual, `ContentUriTrigger` auto-index, and 6-hour periodic workers so progress (`done / total` and `%`) never fluctuates or overlaps.
- **Auto-Index New Images:** Optional toggle using `WorkManager` `ContentUriTrigger` on `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` + periodic fallback + incremental resume sync.
- **Jetpack Compose Material 3 UI:** Dedicated **Semantic Search** and **Model & Index** tabs, similarity badges, and an inspector sheet with copyable OCR text and similarity score.

---

## How to Use It

### 1. Install & Index
1. Download the universal APK (`SemanticPickerSearch-v1.0.0-universal.apk`) from the [Releases](../../releases) page and install it on an **Android 13+ (API 33+)** device.
2. Open **Semantic Picker Search** and tap **Grant Photo Access** (plus Notifications if you want background progress).
3. Tap **Start Index** to encode your existing photos locally (newest images first).
4. *(Optional)* Keep **Auto-index new images** enabled so newly saved photos and screenshots are encoded automatically.

### 2. Enable in the System Photo Picker (One-Time ADB Setup)
Android's `MediaProvider` only lists `CloudMediaProvider` packages included in `mediaprovider/allowed_cloud_providers`. Connect your phone via USB Debugging and run:

```bash
# Allowlist Semantic Picker Search (keep Offline Picker Search / Google Photos if you also want them listed)
adb shell device_config put mediaprovider cloud_media_feature_enabled true
adb shell device_config put mediaprovider allowed_cloud_providers com.khronos.semanticpickersearch,com.khronos.pickersearch,com.google.android.apps.photos
```

*(If GMS/Phenotype background sync resets `device_config` flags on your device, lock overrides with `adb shell cmd device_config set_sync_disabled_for_tests persistent`. If the new provider doesn't appear immediately in Cloud media settings, run `adb shell am force-stop com.google.android.providers.media.module` once.)*

### 3. Select the Provider & Search
1. Tap **Open Cloud Media Settings** inside **Semantic Picker Search** (or tap **⋮ → Settings** inside the Photo Picker).
2. Select **Semantic Picker Search**.
3. Open the System Photo Picker in any app — tap the **Search** bar at the top and type either a visual description (`"yellow scooter"`) or text printed inside a screenshot/photo.

---

## Trade-offs & Notes

- **One active Cloud Media app at a time:** Android's Photo Picker lets you pick one active `CloudMediaProvider` at a time. Switch anytime between **Semantic Picker Search**, **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)**, or Google Photos in **Cloud media settings**.
- **Initial encoding time & APK size:** Bundling ONNX Runtime + MobileCLIP-S0 weights across all 4 ABIs (`arm64-v8a`, `armeabi-v7a`, `x86`, `x86_64`) makes the universal APK ~280 MB, and initial full-library vector encoding runs at a few photos per second depending on CPU; all subsequent syncs are incremental.

---

## Build from Source

### Prerequisites
- JDK 17
- Android SDK (`compileSdk 36`, `minSdk 33`)

### Build Universal APK
```bash
git clone https://github.com/Xiaon67/semantic-picker-search.git
cd semantic-picker-search
./gradlew assembleRelease
```

*(The `release` build type is currently configured to sign with the standard debug keystore out of the box for easy local side-loading; configure your own `signingConfig` in `app/build.gradle.kts` if publishing to a store.)*

---

## Tech Stack
- **UI:** Kotlin, Jetpack Compose, Material 3, Coil
- **Vision & Language Embeddings:** [Xenova/mobileclip_s0](https://huggingface.co/Xenova/mobileclip_s0) via Microsoft ONNX Runtime Android (`1.20.0`)
- **OCR:** Google ML Kit Text Recognition (`16.0.1`)
- **Storage & Search:** SQLite WAL + FTS4 (`unicode61`) + in-memory INT8 `VectorIndex`
- **Background Work:** AndroidX WorkManager (`ContentUriTrigger` + Foreground Service)
- **System Integration:** `android.provider.CloudMediaProvider`

## Related Project
- **[Offline Picker Search](https://github.com/Xiaon67/offline-picker-search)** — Lighter ML Kit OCR + Image Labeling version (`com.khronos.pickersearch`).

## License
[MIT](LICENSE)
