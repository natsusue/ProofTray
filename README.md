# ProofTray

[English](README.en.md)

用于尼康和索尼相机选片、传图的 Android 应用，支持基础调色和 LUT。

## 下载

从 [Releases](../../releases/latest) 获取 `ProofTray-<版本>-release.apk`。

需要 Android 10 或更高版本。覆盖安装旧版本会保留图库、评分和已配对的相机。

0.10.1 起应用 ID 改为 `org.prooftray.app`。0.10.0 及更早的版本无法覆盖升级，需要重新安装并配对相机，原有图库和评分不会迁移。

## 功能

- 尼康、索尼相机配对，浏览存储卡，选择性下载原片
- 每次拍摄后通过蓝牙自动传输便携 JPEG（仅尼康）
- 传输队列，支持取消和重试，兼容机型可续传
- 评分、标签、组合筛选、RAW/JPEG 配对、连拍分组、同步比较
- RGB 直方图、逐通道曲线、分色调整、CUBE / HaldCLUT LUT、`.ptlook` 预设
- 边框模板、批量导出 JPEG / PNG、从 RAW 导出 16 位 Log TIFF
- 在其他编辑器中打开副本

## 已测试设备

| 相机 | 手机 |
| --- | --- |
| Nikon Z6 II | 小米 17 Pro Max（Android 16） |
| Sony A7M5 | 小米 17 Pro Max（Android 16） |

## 使用

1. 在相机的智能手机连接菜单中开始配对。在应用中点「导入 → 添加相机」，确认配对码。
2. 点「连接相机 Wi-Fi」浏览存储卡。长按首张，再长按同屏末张可选择两者之间的照片。首张滑出屏幕后，长按只切换当前照片。双指缩放可调整网格密度。
3. 在「任务」中查看传输进度。点相机传输通知直达导入任务，点位置同步通知打开对应设置。导入完成时点「在图库查看」可打开照片。前台使用应用内提示，后台使用静默通知，自动导入按日汇总。
4. 在「图库」中批量评分、标记、编辑标签或移出列表后，可点提示条的「撤销」恢复最近一次改动。导入候选也可撤销移出。确认「清空本次选片列表」会清理此前移出的远程候选及其预览，保留手机文件和导入历史。
5. 查看大图时可单击切换控件，在原始倍率下向下拖动关闭，未拖到关闭距离时照片会回到原位。照片操作菜单内可查看拍摄信息，或开启「评分或标记后自动下一张」。
6. 在导出框的「保存到」选择「分享」，生成临时副本后使用系统面板选择接收应用。准备期间只有「取消分享」按钮会中止操作。分享返回后，临时副本有一小时读取期，之后由应用启动清理或系统定时任务回收。Log TIFF 仍需保存到文件夹。

## 构建

| 依赖 | 版本 |
| --- | --- |
| JDK | 17 |
| Android SDK / Build Tools | 36 / 36.0.0 |
| NDK | 28.2.13676358 |
| CMake | 3.22.1 |

```sh
git clone --recurse-submodules <仓库地址>
./gradlew :app:assembleDebug      # Windows: .\gradlew.bat :app:assembleDebug
```

APK 输出到 `app/build/outputs/apk/debug/app-debug.apk`。
PR 会触发 [Build](.github/workflows/build.yml) 工作流，构建调试 APK 并运行 JVM 单元测试，也可手动启动。
在 Ubuntu 上本地构建桌面 C++ 核心和 Log TIFF 测试时，使用 [Ubuntu 脚本](core/README.md#ubuntu-build)。

## 源码结构

| 路径 | 内容 |
| --- | --- |
| `app/src/main/java/org/prooftray/app/` | Kotlin 源码 |
| `app/src/main/cpp/` | JNI 适配层 |
| `app/src/test/` | JVM 测试 |
| `core/` | C++20 核心：目录查询、协议编解码、RAW、调色。[说明](core/README.md) |
| `third_party/` | LibRaw、libtiff、furble。[依赖管理](third_party/README.md) |
| `licenses/` | 第三方许可文本 |

源码包名和应用 ID 均为 `org.prooftray.app`。`core/` 可以作为独立项目在 CLion 中打开。

## 发布

1. 在 **Settings → Secrets and variables → Actions** 中添加：
   - `ANDROID_KEYSTORE_BASE64`：Base64 编码的 Release 密钥库，密钥别名为 `prooftray`
   - `ANDROID_KEYSTORE_PASSWORD`：密钥库密码，同时用作密钥密码
2. 推送到 `master` 后自动运行 **Release**。也可在默认分支上从 **Actions → Release** 手动运行。

工作流将补丁版本号和 `versionCode` 各加 1，签名 APK，推送版本提交和 `v<版本>` 标签，并在 GitHub Releases 发布 APK 和源码包。
在同一提交上重新运行会沿用该版本。有新推送时，以更新的提交为准。下次推送前先同步远端的版本提交。

## License

[Apache License 2.0](LICENSE)。第三方许可见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
