<p align="center">
  <img src=".github/assets/prooftray-logo.svg" alt="ProofTray Logo" width="96" height="96">
</p>

<h1 align="center">ProofTray</h1>

<p align="center">
  <a href="https://github.com/natsusue/ProofTray/actions/workflows/release.yml"><img src="https://github.com/natsusue/ProofTray/actions/workflows/release.yml/badge.svg" alt="Release"></a>
  <a href="https://github.com/natsusue/ProofTray/releases/latest"><img src="https://img.shields.io/github/v/release/natsusue/ProofTray" alt="Latest Release"></a>
  <a href="LICENSE"><img src="https://img.shields.io/github/license/natsusue/ProofTray" alt="License"></a>
  <img src="https://img.shields.io/badge/Android-10%2B-3DDC84?logo=android&logoColor=white" alt="Android 10+">
</p>

<p align="center">
  <a href="README.md">简体中文</a> · English
</p>

**ProofTray** is an open-source Android camera companion and mobile photo-editing workbench for Nikon and Sony shooters, with full support for managing and editing photos already on your phone.

Browse your camera's memory card wirelessly and pull only the originals you want, pair RAW+JPEG shots, fold bursts, compare focus side by side, grade with a native RAW / Log color pipeline, apply LUTs and EXIF frames, and export finished images or 16-bit Log TIFFs. The Android UI and system integration are built with Kotlin and Jetpack Compose, while camera protocols, catalog indexing, RAW decoding, and color processing live in a platform-independent C++20 core.

## Installation & Compatibility

Requires **Android 10 or later**. Download `ProofTray-<version>-release.apk` from the [latest release](https://github.com/natsusue/ProofTray/releases/latest).

Direct camera transfer supports selected **Nikon** and **Sony** bodies. Pairing, image transfer, and location sync have been verified with the **Nikon Z6 II** and **Sony A7M5 (ILCE-7M5)** on a **Xiaomi 17 Pro Max (Android 16)**.

<details>
<summary>Upgrading from an older version</summary>

- **0.10.1 or later**: Install the new APK over your existing copy to keep your library records, ratings, and paired cameras.
- **0.10.0 or earlier**: Used a legacy application ID; install the new app separately and pair your camera again. Old library records and ratings cannot be migrated.

</details>

## User Guide

### Import Photos

- **Direct wireless transfer**: Start smartphone pairing on your camera, then open **Import** (导入) → **Connect camera** (连接相机) → **Add camera** (添加相机) in ProofTray and confirm the pairing code. Join the camera's Wi-Fi—or connect to the same router and choose **Connect via LAN** (通过局域网连接) on supported bodies—to browse the card and import selected originals. To select a contiguous range, long-press the first and last photos currently on screen.
- **Task queue & resume**: Track transfer progress, cancel, or retry in **Tasks** (任务). Supported cameras can resume interrupted transfers.
- **Auto-import & location sync**:
  - In **Settings → Auto import** (自动导入), pick JPEG, RAW, or RAW + JPEG to automatically pull new shots while connected over camera Wi-Fi.
  - Supported Nikon bodies can also send compact ~2 MP JPEGs over Bluetooth when automatic selection for sending is enabled in-camera.
  - Enable **Use phone location** (使用手机位置) under location sync settings to geotag subsequent shots with your phone's GPS. Tap the camera name to switch between multiple paired bodies.
- **Local phone photos**: Open the top-right menu in **Library** (图库) and choose **Add phone photos** (添加手机照片). Supports **JPEG, PNG, HEIF (`.heic` / `.hif`), TIFF**, and common RAW formats including **NEF, ARW, DNG, CR2/CR3, and RAF**.

### Cull & Compare

- **RAW + JPEG pairing & burst folding**: Matching RAW and JPEG files pair automatically, and burst sequences can be collapsed into stacks.
- **Synchronized focus comparison**: Select two to four photos in the library and tap **Compare** (比较) to inspect details with synchronized zoom and pan.
- Pinch to **3×** and pause briefly in the viewer or comparison view to load a higher-resolution preview. A short message confirms the switch.
  Zoom reaches 16×. Double-tap stays at 2.5×. For camera-only photos, the app temporarily reads the original over the current Wi-Fi connection.
  Large files take longer. Previewing a photo leaves the gallery and import history unchanged.
- **Filtering & batch actions**: Jump by capture date, save reusable filters (such as "4+ star RAWs"), and enable auto-advance after rating or marking in the full-screen viewer. Batch ratings, marks, tag edits, and list removals all support undo.

### Color Grading & Frames

Select one or more photos in the library and tap **Color** (调色) or **Frame** (边框) to open the unified editor. Switch freely between grading and framing with full undo/redo; on tablets and landscape screens, the preview and tools sit side by side.

- **LUT grading**: Import 1D or 3D `.cube` files or 8-bit sRGB HaldCLUT PNGs. Preview looks via thumbnails, dial intensity, press and hold the image to compare with the original, and save or export `.ptlook` presets.
- **Detailed color controls**: Live RGB histogram, exposure and tone sliders, composite RGB and per-channel R/G/B curves, 8-band HSL, and four color wheels (shadows, midtones, highlights, and global).
- **RAW Log LUT pipeline**: Choose the curve and gamut expected by your LUT under **LUT input** (LUT 输入). ProofTray converts linear RAW data into that gamut and encodes it with the target Log curve before applying the LUT.
- **EXIF frames**: Includes **14 built-in templates** (classic dual-column, film strip, postage stamp, gallery mat, and more) that automatically populate camera, lens, focal length, aperture, shutter speed, and ISO from EXIF. Customize aspect ratio, margins, backgrounds (solid, gradient, blur, texture), layers, custom logos/fonts, and import or share `.ptframepack` bundles.

<details>
<summary>LUT specifications and supported input curves / gamuts (14 total)</summary>

- **1D `.cube`**: 2–65,536 samples per channel.
- **3D `.cube`**: 2–65 samples per edge (red-fastest, tetrahedral interpolation).
- **HaldCLUT PNG**: Levels 2–12, 8-bit sRGB RGB or fully opaque RGBA.

Standard sRGB photos can use sRGB LUTs directly. For Rec.709 LUTs, select `Rec.709 γ2.4` to convert the input encoding first. Linear and Log inputs are available for RAW files:

| Input curve | Gamut |
| --- | --- |
| sRGB | sRGB |
| Rec.709 γ2.4 | Rec.709 |
| Linear (RAW) | Rec.709 |
| S-Log2 | S-Gamut |
| S-Log3 | S-Gamut3.Cine / S-Gamut3 |
| N-Log | BT.2020 |
| V-Log | V-Gamut |
| Canon Log 2 / Canon Log 3 | Cinema Gamut |
| RED Log3G10 | REDWideGamutRGB |
| D-Log | D-Gamut |
| ARRI LogC3 (EI 800) | ARRI Wide Gamut 3 |
| ARRI LogC4 | ARRI Wide Gamut 4 |

</details>

### Export & Share

- **Finished exports**: Batch-export selected photos as JPEG or PNG at original dimensions or a capped long edge to the system gallery, a chosen folder, or **Share** (分享).
- **Edit a copy**: Select a photo and choose **Edit a copy** (系统编辑副本) from the overflow menu to hand an independent copy to another editor without touching the original.
- **16-bit Log TIFF**: Export RAW files directly as Deflate-compressed 16-bit Log TIFFs (without embedding an sRGB ICC profile) for further grading in desktop tools.

## Architecture & Engineering

ProofTray keeps UI, permissions, and platform services in Kotlin on Android while pushing protocol codecs, catalog queries, RAW decoding, and color processing into a portable **C++20 core (`core/`)**. This allows fast desktop builds and unit testing while keeping live preview and final export aligned.

- **Camera Connectivity**
  - **Nikon**: BLE GATT with Blowfish challenge-response pairing and encrypted Wi-Fi credential decryption, PTP/IP over Wi-Fi AP or LAN, Classic Bluetooth RFCOMM (SPP) auto-transfer, and 41-byte WGS-84 UTC location/clock sync packets.
  - **Sony** uses Android GATT for pairing and hotspot wake-up. PTP/IP command and event channels run over a camera hotspot or LAN.
    Cameras with access authentication use **JSch SSH** with SHA-256 host key verification and in-memory credentials.
    Imports support Contents Transfer v4.0+, dual-slot capture dates, chunked reads and legacy MTP. Location sync uses DD00 over BLE.
  - **Storage & resumable transfers**: Persistent download queues with validated byte-offset checkpoints and `fsync`. Camera originals are written byte-for-byte to MediaStore; phone photos are referenced via persisted SAF URIs without copying; file deletion always requires explicit in-app confirmation.
- **Imaging & Color Pipeline**
  - **RAW decoding & default rendering**: Powered by **LibRaw** (including Sony `ILCE-7M5` / ARW6 and Nikon HE support) with FD-backed streaming reads. Default SDR presentation adapts the **Adobe DNG SDK** matrix reference pipeline (linear sRGB → ProPhoto D50 → exposure/highlight shoulder → ACR3 tone curve → sRGB), without bundling proprietary vendor DCP profiles.
  - **Preview / export parity**: Real-time previews run on **OpenGL ES 3.0** by baking tone adjustments into a **65³ 3D LUT**, matching the C++20 export pipeline (linear-light exposure/white balance, 1D/3D tetrahedral LUT interpolation, and sRGB curves / 8-band HSL / 4-wheel color grading).
  - **16-bit Log TIFF & HEIF**: Log TIFF export streams scanline-by-scanline via **libtiff 4.7.2**, bypassing Android's 8-bit `Bitmap` limit with per-row cancellation. Camera HEIF (`.hif` / `.heic`) uses bundled **libheif + libde265** software decoding (embedded thumbnails for browsing, primary image for editing and export).
- **Catalog & Frame Engine**
  - **C++20 catalog engine**: Filtering, sorting, RAW+JPEG pairing, and heuristic burst folding run in a single batch call inside `core/src/catalog.cc`, returning group indices across JNI with no pixel buffers crossing the boundary.
  - **Frame engine**: Resolution-independent layer tree using oriented short-side units, portrait/landscape variants, EXIF field binding, and `.ptframepack` ZIP bundles with SHA-256 asset manifests.

### Repository Layout

```text
.
├── app/
│   ├── src/main/java/org/prooftray/app/  # Kotlin + Jetpack Compose UI, camera links, export & frame engine
│   ├── src/main/cpp/                     # JNI adapters (libprooftray / libprooftray_raw / libprooftray_heif)
│   └── src/test/                         # JVM unit tests
├── core/                                 # Portable C++20 core library & CTest suite (standalone CLion project)
└── third_party/                          # Pinned submodules & native deps (LibRaw / libtiff / libheif / libde265 / furble)
```

## Build & Test

Android builds require **JDK 17**, **Android SDK 36**, **Build Tools 36.0.0**, **NDK `28.2.13676358`**, and **CMake `3.22.1`** (ABIs: `arm64-v8a`, `x86_64`). Native dependencies are pinned as Git submodules, so clone recursively:

```sh
git clone --recurse-submodules https://github.com/natsusue/ProofTray.git
cd ProofTray

# Build the debug APK (on Windows, use .\gradlew.bat)
./gradlew :app:assembleDebug

# Run JVM unit tests
./gradlew :app:testDebugUnitTest
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Pull requests automatically build the debug APK and run JVM tests via the [Build workflow](.github/workflows/build.yml).

To build and test the **C++20 core** directly on desktop (or open `core/` standalone in CLion):

```sh
cmake -S core -B out/core
cmake --build out/core --config Debug
ctest --test-dir out/core -C Debug --output-on-failure
```

See [C++ core and Ubuntu build instructions](core/README.md#ubuntu-build) for the one-command Ubuntu + Log TIFF test script, and [Third-party dependency management](third_party/README.md) for submodule pinning details.

<details>
<summary>Publishing a signed APK (GitHub Actions)</summary>

Configure signing secrets under **Settings → Secrets and variables → Actions**:

- `ANDROID_KEYSTORE_BASE64`: Base64-encoded release keystore (key alias `prooftray`).
- `ANDROID_KEYSTORE_PASSWORD`: Password for both the keystore and key.

Pushing to `master` or running the [Release workflow](.github/workflows/release.yml) increments the patch version and `versionCode` by default.
To select a version, change only `version.properties` in the final commit. Increase `versionName` and increment `versionCode` by one.
Use the commit title `chore(release): v<version>` so the workflow uses that version directly.

The workflow publishes a 16 KB page-aligned signed APK and a complete source archive (including submodules) under tag `v<version>`.
Rerunning on the same commit reuses its version. Pull the version commit before pushing again.

</details>

## Credits

The UI and interaction layer were built by **Lord GPT** and **Hachimi (Gemini)**. The C++ core (camera protocols, catalog engine, RAW decoding, and color pipeline) was built jointly by **this small carbon-based model (me)** and **GPT**.

If the interface feels polished, credit goes to my two silicon colleagues; if something breaks down in the native layer, the carbon-based model is probably to blame—feel free to open an issue.

## License

Original code and documentation are licensed under the [Apache License 2.0](LICENSE). See [Third-party notices](THIRD_PARTY_NOTICES.md) for dependency licenses (all license texts are also bundled into the APK and viewable offline under **Settings → About → Open source and licenses**).
