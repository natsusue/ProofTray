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
  简体中文 · <a href="README.en.md">English</a>
</p>

**ProofTray** 是一款开源的 Android 相机伴侣与移动端照片处理工具，面向尼康与索尼用户，同时也支持直接管理与编辑手机本地照片。

你可以在手机上无线浏览相机存储卡并按需导入原片，完成 RAW+JPEG 配对、连拍整理与多图合焦对比，使用原生 RAW / Log 色彩管线进行调色、套用 LUT 与 EXIF 边框，并导出成片或 16-bit Log TIFF。应用上层使用 Kotlin 与 Jetpack Compose 构建，底层协议、图库索引、RAW 解码与色彩处理均实现在平台无关的 C++20 核心库中。

## 安装与支持范围

需要 **Android 10 及以上**系统。从发布页下载 `ProofTray-<版本>-release.apk` 即可安装：[下载最新版](https://github.com/natsusue/ProofTray/releases/latest)

相机直连支持部分 **Nikon** 与 **Sony** 机型，已在 **小米 17 Pro Max（Android 16）** 上完成 **Nikon Z6 II** 与 **Sony A7M5（ILCE-7M5）** 的配对、传图与定位同步验证。

<details>
<summary>从旧版本升级</summary>

- **0.10.1 及以上版本**：直接覆盖安装，保留既有图库记录、评分与已配对相机。
- **0.10.0 及更早版本**：使用了旧的应用 ID，需独立安装新版并重新配对，旧版图库记录与评分无法迁移。

</details>

## 使用指南

### 导入照片

- **相机无线直连**：在相机开启智能手机配对后，于 ProofTray「导入 → 连接相机 → 添加相机」中核对配对码。连上相机 Wi-Fi（支持局域网传图的机型可接入同一网络后选择「通过局域网连接」）即可浏览存储卡并挑选原片导入；依次长按同屏首尾两张照片可快速连选。
- **任务队列与续传**：在「任务」页可查看传输进度、取消或重试，支持的机型支持断点续传。
- **自动导入与位置同步**：
  - 在「设置 → 自动导入」选择 JPEG、RAW 或 RAW + JPEG，连接相机 Wi-Fi 后新拍照片会自动传至手机。
  - 支持的尼康机型可通过蓝牙自动传输约 200 万像素 JPEG（需在机身开启「自动选择发送」）。
  - 在「设置 → 位置同步」启用「使用手机位置」，可为后续拍摄写入手机 GPS 坐标；多台已配对相机可直接点击相机名称切换。
- **导入手机本地照片**：在「图库」右上角菜单选择「添加手机照片」，支持 **JPEG、PNG、HEIF（含 `.heic` / `.hif`）、TIFF**，以及 **NEF、ARW、DNG、CR2/CR3、RAF** 等常见 RAW 文件。

### 挑片与对比

- **RAW + JPEG 配对与连拍折叠**：同一拍摄的 RAW 与 JPEG 自动配对展示，连拍序列可折叠为组。
- **多图同步对比**：在图库选中 2–4 张照片点击「比较」，可同步缩放与平移以检查对焦细节。
- 在单图或比较页双指放大到 **3 倍**并稍作停留，即可自动进入**超清预览**。切换时会短暂提示，最高可放大到 16 倍。双击仍为 2.5 倍。
  应用优先读取手机文件。照片仅在相机上时，会通过当前 Wi-Fi 连接临时读取整张原片，不写入相册或导入历史。大文件需要等待，换图或退出预览会释放临时文件。
- **筛选与批量操作**：支持按拍摄日期跳转、保存常用筛选条件（如「四星以上的 RAW」），以及大图模式下「评分或标记后自动下一张」。批量打星、标记、修改标签与移出列表均支持撤销。

### 调色与边框

在图库中选中单张或多张照片，点击「调色」或「边框」进入统一编辑器。编辑过程中可在两项之间自由切换，支持撤销与重做；在平板或横屏设备上，预览画面与工具面板自动并排显示。

- **LUT 调色**：支持导入 1D / 3D `.cube` 或 8 位 sRGB HaldCLUT PNG。支持缩略图实时试色、强度调节、长按画面对比原图，以及保存/导出 `.ptlook` 预设。
- **精细色彩调节**：提供实时 RGB 直方图、基础曝光与影调、RGB 总曲线及红/绿/蓝单通道曲线、8 色段 HSL，以及阴影 / 中间调 / 高光 / 全局四色轮。
- **RAW Log LUT 管线**：在「LUT 输入」中指定目标曲线与色域，ProofTray 会先将线性 RAW 转换至对应色域并完成 Log 编码，再套用 LUT。
- **EXIF 边框**：内置 **14 套模板**（经典双栏、胶片条、邮票、展陈画框等），自动从 EXIF 读取机型、镜头、焦距、光圈、快门与 ISO。支持画幅、留白、背景（纯色 / 渐变 / 模糊 / 纹理）与图层编辑，并支持自定义 Logo、字体与 `.ptframepack` 模板包导入/分享。

<details>
<summary>LUT 文件规格与支持的 14 种输入曲线 / 色域</summary>

- **1D `.cube`**：每通道 2–65,536 个采样点。
- **3D `.cube`**：每边 2–65 个采样点（红通道最快，四面体插值）。
- **HaldCLUT PNG**：2–12 级，8 位 sRGB 的 RGB 或全不透明 RGBA。

普通 sRGB 照片可直接套用 sRGB LUT；使用 Rec.709 LUT 时选择 `Rec.709 γ2.4` 即可先转换输入编码。线性与 Log 输入适用于 RAW 文件：

| 输入曲线 | 色域 |
| --- | --- |
| sRGB | sRGB |
| Rec.709 γ2.4 | Rec.709 |
| Linear（RAW） | Rec.709 |
| S-Log2 | S-Gamut |
| S-Log3 | S-Gamut3.Cine / S-Gamut3 |
| N-Log | BT.2020 |
| V-Log | V-Gamut |
| Canon Log 2 / Canon Log 3 | Cinema Gamut |
| RED Log3G10 | REDWideGamutRGB |
| D-Log | D-Gamut |
| ARRI LogC3（EI 800） | ARRI Wide Gamut 3 |
| ARRI LogC4 | ARRI Wide Gamut 4 |

</details>

### 导出与分享

- **成片导出**：支持整组导出为 JPEG 或 PNG，保留原尺寸或限定长边，保存至系统相册、指定文件夹或直接分享。
- **系统编辑副本**：单选照片后从更多操作选择「系统编辑副本」，将生成独立副本交由其他修图应用处理，不修改原文件。
- **16-bit Log TIFF**：RAW 文件可直接导出为 Deflate 无损压缩的 16-bit Log TIFF（不写入 sRGB ICC），供桌面端专业调色软件继续处理。

## 架构与技术实现

ProofTray 将界面交互、权限与系统服务保留在 Android Kotlin 层，将相机协议编解码、图库筛选分组、RAW 解码和色彩管线下沉至跨平台的 **C++20 核心 (`core/`)**，便于桌面端独立编译测试并保证预览与导出的一致性。

- **相机通信**
  - **Nikon**：BLE GATT 结合 Blowfish 挑战-响应完成配对与加密 Wi-Fi 凭据读取，Wi-Fi AP / 局域网使用 PTP/IP；支持 Classic Bluetooth RFCOMM（SPP）自动传图，以及 41 字节 WGS-84 UTC 定位/对时报文。
  - **Sony** 使用 Android GATT 配对和唤醒热点，通过 Wi-Fi 热点或局域网建立 PTP/IP 命令与事件通道。
    启用访问认证时使用 **JSch SSH 隧道**，校验机身 SHA-256 指纹，凭据仅驻留内存。
    支持 Contents Transfer v4.0+、双卡槽日期目录、分片拉取、旧式 MTP 和 DD00 蓝牙定位同步。
  - **存储与续传**：下载队列持久化校验偏移并 `fsync`；相机原片按原始字节写入相册，手机本地照片仅保存 SAF 持久化 URI 引用，文件删除必须由用户在应用内显式确认。
- **影像与色彩管线**
  - **RAW 解码与默认呈现**：基于 **LibRaw**（含 Sony `ILCE-7M5` / ARW6 与 Nikon HE 解码），通过授权 FD 流式读取；默认 SDR 呈现移植自 **Adobe DNG SDK** 矩阵参考管线（线性 sRGB → ProPhoto D50 → 曝光/高光肩部 → ACR3 色调曲线 → sRGB），不捆绑厂商私有 DCP 配置。
  - **实时预览与导出一致**：预览采用 **OpenGL ES 3.0** 并将色调调节烘焙为 **65³ 3D LUT**，与 C++20 导出管线（线性光曝光/白平衡、1D/3D 四面体插值 LUT、sRGB 曲线/8 色段 HSL/四色轮）对齐。
  - **16-bit Log TIFF 与 HEIF**：Log TIFF 基于 **libtiff 4.7.2** 逐行流式写出，绕开 Android 8-bit `Bitmap` 限制且可随时取消；相机 HEIF（`.hif` / `.heic`）内置 **libheif + libde265** 软解，浏览使用内嵌缩略图，编辑与导出解码主图。
- **图库索引与边框引擎**
  - **C++20 图库引擎**：筛选、排序、RAW+JPEG 配对和连拍启发式折叠在 `core/src/catalog.cc` 中批量完成，通过单次 JNI 调用返回分组结果，不跨边界传递图像像素。
  - **边框引擎**：基于短边归一化坐标与图层树渲染，支持横竖屏变体、EXIF 自动绑定以及带 SHA-256 资源清单的 `.ptframepack` 模板包。

### 目录结构

```text
.
├── app/
│   ├── src/main/java/org/prooftray/app/  # Kotlin + Jetpack Compose UI、相机连接、导出与边框引擎
│   ├── src/main/cpp/                     # JNI 适配层（libprooftray / libprooftray_raw / libprooftray_heif）
│   └── src/test/                         # JVM 单元测试
├── core/                                 # 平台无关的 C++20 核心库与 CTest（可在 CLion 中独立打开）
└── third_party/                          # 固定提交号的子模块与原生依赖（LibRaw / libtiff / libheif / libde265 / furble）
```

## 本地构建与测试

构建 Android 版需要 **JDK 17**、**Android SDK 36**、**Build Tools 36.0.0**、**NDK `28.2.13676358`** 与 **CMake `3.22.1`**（ABI：`arm64-v8a`、`x86_64`）。原生依赖通过 Git submodule 固定版本，克隆时请包含子模块：

```sh
git clone --recurse-submodules https://github.com/natsusue/ProofTray.git
cd ProofTray

# 构建 Debug APK（Windows 请使用 .\gradlew.bat）
./gradlew :app:assembleDebug

# 运行 JVM 单元测试
./gradlew :app:testDebugUnitTest
```

构建产物位于 `app/build/outputs/apk/debug/app-debug.apk`。PR 会自动执行 Debug 构建与 JVM 单测，也可手动触发 [Build 工作流](.github/workflows/build.yml)。

桌面端独立构建与测试 **C++20 核心**（可直接用 CLion 打开 `core/`）：

```sh
cmake -S core -B out/core
cmake --build out/core --config Debug
ctest --test-dir out/core -C Debug --output-on-failure
```

Ubuntu 一键构建与 Log TIFF 测试说明见 [C++ 核心与 Ubuntu 构建说明](core/README.md#ubuntu-build)，子模块与依赖策略见 [第三方依赖管理](third_party/README.md)。

<details>
<summary>发布签名 APK（GitHub Actions）</summary>

在仓库 **Settings → Secrets and variables → Actions** 中配置签名凭据：

- `ANDROID_KEYSTORE_BASE64`：Base64 编码的发布密钥库（密钥别名 `prooftray`）。
- `ANDROID_KEYSTORE_PASSWORD`：密钥库与密钥密码。

推送到 `master` 或手动运行 [Release 工作流](.github/workflows/release.yml) 时，默认自动递增补丁版本号与 `versionCode`。
要指定版本，请在最后一次提交中只修改 `version.properties`，提高 `versionName` 并将 `versionCode` 加 1，提交标题使用 `chore(release): v<版本>`。工作流会直接使用该版本。

工作流生成 16 KB 页对齐的签名 APK 与含子模块的完整源码包，并打上 `v<版本>` 标签。同一提交重跑沿用同一版本，下次推送前请先同步远端版本提交。

</details>

## 开发分工

本项目的 UI 与交互部分由 **GPT 大人** 与 **哈吉米（Gemini）** 完成；C++ 核心部分（相机协议、图库索引、RAW 解码与色彩管线）由**我这个碳基小模型**与 **GPT** 共同完成。

界面看着顺眼请归功于两位硅基同事；底层若是出了什么 Bug，大概率还是碳基小模型背锅，欢迎提 Issue 反馈。

## 许可证

原创代码与文档基于 [Apache License 2.0](LICENSE) 开源；第三方依赖许可见 [第三方许可说明](THIRD_PARTY_NOTICES.md)（完整许可文本均已打入 APK，可在应用内「设置 → 关于 → 开源与许可」离线查看）。
