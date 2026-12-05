# SoundLayer 0.1

SoundLayer 是一个 Android 混音台。首次打开后点底部「播放」，即可叠加轻雨和棕噪音。使用 Android 系统文件选择器可导入本地音频。播放本地音轨时打开选择器会暂时暂停这些音轨，返回时继续。旋转保留当前音轨、音量和播放状态。仅播放本地音轨时，切到桌面会暂停。

## 网络音源

打开「网络音源 → 添加链接」，粘贴有权播放的 YouTube 或 Bilibili 单视频链接并点「解析」。支持常见的视频地址及 `youtu.be`、`b23.tv` 短链。仍可添加 Wikimedia Commons 音频文件页和 HTTPS 音频直链。解析失败时可回到原平台打开链接。应用保存成功解析的平台或 Commons 原页面，临时流地址和请求头仅保留在当前进程中。

网络音轨有独立的播放、暂停、进度和 ASMR 音量控制。底部按钮控制本地音轨，每条环境音保留原有音量滑块。网络音轨播放时，切到桌面或锁屏会继续混音。应用在后台时，暂停、结束或移除网络音轨会停止后台混音并撤下播放通知。

### 实现与维护

- `:source-resolver` 提供独立的解析接口和 yt-dlp 适配器。应用通过原有的 `NetworkSourceController` 调度解析，Media3 ExoPlayer 继续负责播放、Range 跳转与逐轨音量。平台解析设有 45 秒超时，取消时中断 Android 封装的阻塞调用。
- Android 封装固定为 Maven Central 的 `io.github.junkfood02.youtubedl-android:library:0.18.1`。APK 打包 Python、yt-dlp、EJS 和 QuickJS。解析只取单视频的渐进式 HTTPS M4A 或 WebM 音频，播放无需安装 FFmpeg 或 aria2c。保留来源所需的 User-Agent、Referer、Origin 等公共请求头。播放器自行管理 Range 请求。直播、播放列表、仅有分段或视频流的结果以及需要 Cookie、登录、付费、DRM 或地区访问授权的内容不在支持范围内。 [封装源码和集成说明](https://github.com/yausername/youtubedl-android/tree/0.18.1)
- 解析模块打包 yt-dlp 官方 `2026.11.23` 的 Python zipapp，内含 EJS `0.8.0`。应用首次使用新版载荷时替换封装的旧副本，运行时无需下载更新。对应文件是 `source-resolver/src/main/res/raw/ytdlp`，SHA-256 为 `e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256`。升级时应同步更新解析模块中的载荷版本。 [yt-dlp 发行版与源码](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.11.23) · [EJS 0.8.0 源码](https://github.com/yt-dlp/ejs/tree/0.8.0)
- 临时 CDN 地址可能过期。遇到 401、403、404 或 410，重新解析原链接可取得新地址，并从该音源上次出错的位置准备播放。平台响应、YouTube EJS 兼容性和站点限流都会影响解析。更新封装时需核对 yt-dlp、EJS、QuickJS 和 Python 的版本配合，并复测两站、原生 ABI 及 16 KB 页设备。 [yt-dlp EJS 说明](https://github.com/yt-dlp/yt-dlp/wiki/EJS) · [Android 16 KB 页要求](https://developer.android.com/guide/practices/page-sizes)
- `MixerPlaybackService` 持有本地和网络播放器。网络播放期间使用 `mediaPlayback` 前台服务及系统媒体会话。整组共享音频焦点，各播放器分别设置增益。失去焦点或耳机拔出时暂停。

### 平台条款与许可证

本项目是个人使用的实验性 Android 应用。请仅使用有权访问且有权按该方式播放的内容。YouTube 服务条款限制自动访问，其 API 开发者政策另有限制音频分离及后台播放。Bilibili 用户协议规定自动获取服务、内容或数据须事先取得明确书面许可。内容许可与平台授权各自适用。 [YouTube 服务条款](https://www.youtube.com/t/terms) · [YouTube API 开发者政策](https://developers.google.com/youtube/terms/developer-policies/) · [Bilibili 用户使用协议](https://www.bilibili.com/opus/720866757074485248)

SoundLayer 源码采用 [GPL-3.0-only](LICENSE)。Android 封装采用 GPL-3.0，Media3 采用 Apache-2.0。上游 yt-dlp 源码使用 Unlicense。Python、QuickJS 和随包 EJS 等组件各自适用上游许可。分发 APK 时须随附适用许可证和声明，并按 GPL 要求提供与该 APK 对应的完整源码和构建材料。内置原创音频见文末的 CC0 声明。 [Android 封装许可证](https://github.com/yausername/youtubedl-android/blob/0.18.1/LICENSE) · [yt-dlp 捆绑组件许可证](https://github.com/yt-dlp/yt-dlp/blob/2026.11.23/THIRD_PARTY_LICENSES.txt) · [Apache 与 GPLv3 兼容性](https://www.apache.org/licenses/GPL-compatibility.html)

## 构建与安装

使用 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0。安装 APK 需要 SDK Platform-Tools。最低支持 Android 8.0（API 26）。工程固定使用 Gradle 8.11.1、Android Gradle Plugin 8.9.2、Kotlin 2.1.21、Compose BOM 2025.05.01、Material 3 1.3.2 和 Media3 1.7.1。

可直接在 Android Studio 中打开工程根目录。使用命令行时，先设置 `JAVA_HOME` 与 `ANDROID_HOME`，再在根目录执行构建和安装命令。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug :source-resolver:lintDebug
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r app/build/outputs/apk/debug/app-debug.apk
```

macOS 和 Linux 使用 `./gradlew :app:assembleDebug :app:lintDebug :source-resolver:lintDebug`。

## 复测

1. 安装后断网并打开应用。点击「播放」，确认两种声音同时可辨。分别把每轨拉到 0% 再恢复，确认另一轨音量和系统媒体音量刻度保持原值。
2. 连续播放至少 17 秒，确认两个 8 秒样例各经过两次循环。全局暂停并恢复，确认两轨一起停、一起继续。播放时旋转屏幕，确认音轨数量、滑块值和播放状态一致。
3. 选择一份已保存到本机的 MP3 或 WAV，确认它与两段样例一起播放。再次打开系统选择器并取消，确认原混音恢复。另用一份以音频类型显示的损坏 WAV 或 MP3，确认只在该轨上显示错误，原有轨道继续播放。
4. 先移除一轨，确认其他轨继续。移除所有轨道，确认没有残留声音。添加一轨后播放并返回桌面，确认声音暂停。
5. 解析下方测试音源的文件页，确认标题、作者、许可与时长。点击网络音轨的播放按钮，再点底部「播放」。拖动进度条，分别调整 ASMR 和轻雨音量，回到桌面并锁屏检查共播。用系统媒体控制暂停，确认后台播放和通知结束。也可以用该文件的 HTTPS 直链复测备用入口。
6. 分别解析有权播放的 YouTube 和 Bilibili 单视频，确认标题和时长。播放网络音轨和两个本地样例，拖动网络进度，分别调节网络和本地音量，息屏至少 10 秒，再用系统媒体暂停键检查前台服务是否退出。解析失败时检查错误提示及原平台入口。

复测音源为 Florian Cuny 的《Liftoff》，CC BY 4.0，原文件未修改。 [音频文件页](https://commons.wikimedia.org/wiki/File:Background_music_-_Liftoff.ogg) · [HTTPS 直链](https://upload.wikimedia.org/wikipedia/commons/8/80/Background_music_-_Liftoff.ogg)

2026-12-05 在 `2509FPN0BC`（Android 17，HyperOS `OS4.0.6.0.XPBCNXM`，4 KB 页）通过 ADB 安装和检查两站。Bilibili 测试音轨时长 `1:02:01`，拖动后跳至约 `2:32`，ASMR、轻雨和棕噪音独立设为 27%、6%、25%。息屏 10 秒后系统仍报告三轨播放，发送媒体暂停后前台服务退出。升级 yt-dlp 后，在同一台手机的最终 APK 中再次确认 Bilibili 能解析并准备播放。YouTube 旧载荷返回的 CDN 地址在准备时被拒绝，升级至 `2026.11.23` 后可播放 `29:27` 的测试音轨，跳至 `1:50` 后缓冲结束并继续输出音频。YouTube 验收覆盖前台播放、跳转和暂停。

此前同一台真机已验证 Commons 音源、HTTPS 直链和本地三轨混音。Commons 文件页返回标题、作者及 CC BY 4.0，设置保存文件页链接，进度可从 `0:00` 跳到 `0:28 / 1:57`。息屏 8 秒后三轨仍播放，发送媒体暂停后前台服务退出。

## 内置音频

`rain.wav` 和 `brown_noise.wav` 是为 SoundLayer 合成的原创样例。轻雨由滤波噪声和短促的水滴声构成。棕噪音由积分式低通滤波生成。两者均为 8 秒、44.1 kHz、16 位单声道 PCM WAV，以 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 发布。
