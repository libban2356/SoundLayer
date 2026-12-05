# SoundLayer 0.1

SoundLayer 是一个 Android 混音台。首次打开后点底部「播放」，即可叠加轻雨和棕噪音。使用 Android 系统文件选择器可导入本地音频。播放本地音轨时打开选择器会暂时暂停这些音轨，返回时继续。旋转保留当前音轨、音量和播放状态。仅播放本地音轨时，切到桌面会暂停。

## 导航与设置

点混音台左上角的菜单按钮，或在主页普通内容区向右滑动，即可打开侧栏。进度条、音量滑块和纵向列表优先响应各自的手势。也可从屏幕左侧边缘向右滑动打开，实际可用区域取决于系统返回手势。主页在菜单顶部，设置在底部。点击遮罩、左滑或按返回键关闭侧栏。设置底部的「关于」显示应用版本、GitHub、项目许可证和已核实的主要第三方许可证入口。

在应用内进入设置或关于时，正在播放的音轨继续播放。返回混音台后可查看当前播放进度及原有音量。

## 网络音源

打开「网络音源 → 添加链接」，粘贴有权播放的 YouTube 或 Bilibili 单视频链接并点「解析」。支持常见的视频地址及 `youtu.be`、`b23.tv` 短链，也可使用 Wikimedia Commons 音频文件页、HTTPS 音频直链及扩展名为 `.m3u8` 或 `.mpd` 的 HTTPS 点播清单。解析失败时可回到原平台打开链接。应用保存成功解析的平台或 Commons 原页面和不带查询参数的直链。解析器生成的临时流地址和请求头只保留在当前进程。

网络音轨有独立的播放、暂停、进度和 ASMR 音量控制。底部按钮控制本地音轨，每条环境音保留原有音量滑块。网络音轨播放时，切到桌面或锁屏会继续混音。应用在后台时，暂停、结束或移除网络音轨会停止后台混音并撤下播放通知。

### 实现与维护

- `:source-resolver` 提供独立的解析接口和 yt-dlp 适配器。应用通过原有的 `NetworkSourceController` 调度解析，Media3 ExoPlayer 继续负责播放、Range 跳转与逐轨音量。平台解析设有 45 秒超时，取消时中断 Android 封装的阻塞调用。
- Android 封装固定为 Maven Central 的 `io.github.junkfood02.youtubedl-android:library:0.18.1`。APK 打包 Python、yt-dlp、EJS 和 QuickJS。解析只取单视频的渐进式 HTTPS M4A 或 WebM 音频，播放无需安装 FFmpeg 或 aria2c。保留来源所需的 User-Agent、Referer、Origin 等公共请求头。播放器自行管理 Range 请求。直播、播放列表、仅有分段或视频流的结果以及需要 Cookie、登录、付费、DRM 或地区访问授权的内容不在支持范围内。 [封装源码和集成说明](https://github.com/yausername/youtubedl-android/tree/0.18.1)
- 解析模块打包 yt-dlp 官方 `2026.11.23` 的 Python zipapp，内含 EJS `0.8.0`。应用首次使用新版载荷时替换封装的旧副本，运行时无需下载更新。对应文件是 `source-resolver/src/main/res/raw/ytdlp`，SHA-256 为 `e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256`。升级时应同步更新解析模块中的载荷版本。 [yt-dlp 发行版与源码](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.11.23) · [EJS 0.8.0 源码](https://github.com/yt-dlp/ejs/tree/0.8.0)
- 临时 CDN 地址可能过期。遇到 401、403、404、410 或未能按 EOF 处理的 416，播放器尝试通过已有解析器刷新已知来源，从出错位置继续。表示版本一致时，新地址复用已有分片。平台响应、YouTube EJS 兼容性和站点限流都会影响解析。更新封装时需核对 yt-dlp、EJS、QuickJS 和 Python 的版本配合，并复测两站、原生 ABI 及 16 KB 页设备。 [yt-dlp EJS 说明](https://github.com/yt-dlp/yt-dlp/wiki/EJS) · [Android 16 KB 页要求](https://developer.android.com/guide/practices/page-sizes)
- `MixerPlaybackService` 持有本地和网络播放器。网络播放期间使用 `mediaPlayback` 前台服务及系统媒体会话。整组共享音频焦点，各播放器分别设置增益。失去焦点或耳机拔出时暂停。

### 音频缓存

- `AudioCacheManager` 在进程内共享一个 Media3 `SimpleCache`，通过 `StandaloneDatabaseProvider` 持久化索引。媒体分片保存在应用专用目录 `no_backup/streaming_audio`，无需公共存储权限。下载的数据按约 1 MiB 切片，已提交的分片在应用关闭、进程终止及设备重启后仍可复用。强制结束进程时，当前尚未提交的分片可能需要重取。
- `CacheDataSource` 先读取已缓存的字节区间，再向服务器请求缺失数据。来源支持 Range 时，前后跳转可只下载缺口。服务器忽略 Range 并返回 200 时，Media3 从响应开头跳过所需字节，远距离首次跳转可能更慢，也可能重复传输跳过的字节。
- YouTube、Bilibili 的缓存标识包含平台、媒体 ID、分 P 对应的 ID 或 CID、格式、编码参数和可获得的版本信息。Commons 使用文件 SHA-1。普通直链按完整 URL（去掉片段标识）计算哈希。未知直链的查询参数可能区分实际资源，因此更换其签名 URL 可能生成新条目。已知内容长度变更时，缓存会按新版本重新加载。普通直链在相同地址原地替换且长度一致时，可通过删除该条目强制取回新版本。
- 渐进式音频完整缓存后可通过原链接离线打开。需要解析的平台音源在离线时可通过此前成功解析的相同原页面链接尝试读取缓存。部分缓存的文件须具备解封装所需的头部、索引和目标区间。
- 直链 HLS/DASH 按各媒体段的完整地址和字节区间缓存。在线时优先重新获取清单，连接失败时尝试本地副本。未重定向且小于 512 KiB 的 HLS 主清单、已结束的 HLS 媒体清单及静态 DASH 清单可从磁盘离线重开。离线所选轨道所需的清单、初始化段和媒体段都须留在缓存中。清单保存在应用专用缓存目录，可能包含源站给出的分段地址。分段条目显示磁盘占用，完整性需结合实际选轨判断。解密密钥不写入磁盘，直播、DRM 和需要登录的来源不在支持范围内。使用变化的分段签名地址或重定向清单时，离线复用受限。
- `DefaultLoadControl` 独立管理内存缓冲，目标约 60 秒，并考虑 12 MiB 的分配目标。仅 Wi-Fi 额外预缓冲启用时，非 Wi-Fi 路径保留约 15 秒的正常播放缓冲。暂停同样受缓冲上限约束，单次媒体段读取或格式探测可能跨过目标。进度条的主色、浅色和灰色分别表示播放位置、播放器可用的缓冲和待加载部分。磁盘中可能存在其他非连续区间，界面只在设置中显示其占用及可判定的完整状态。
- 通过「侧栏 → 设置 → 音频缓存」查看已提交分片的真实占用、开关自动写入或管理单条缓存。关闭自动写入后仍可读取已有缓存。占用仅统计已提交分片，SQLite 索引和写入中的临时文件另占空间。播放进度条继续展示播放器的时间缓冲。
- 首次安装及没有有效容量配置时默认 200 MB。可选 50、100、200、500 MB，1、2、5 GB，自定义正整数 MB 或 GB，以及「不限制」。旧版保存的容量会保留。容量采用二进制换算，1 KB = 1,024 字节，1 MB = 1,024 KB，1 GB = 1,024 MB。
- 降低上限后，同一缓存会按分片最近使用时间执行淘汰。正在读取的分片在文件关闭前保留，写入中的临时分片在提交前单独保留。读取释放后会再次检查上限。受保护资源可能使占用暂时超出上限。
- 「不限制」停用固定容量淘汰。所有容量模式在每个新分片写入前都检查可用空间，并为设备保留至少 256 MB 余量及本应用其他在途分片的空间。如果不足，当前请求仍可从源站播放并读取已有缓存。后续请求在空间恢复时可重新写入。存储余量以写入前的检查为准，其他应用的同时写入由 Android 管理。
- 单条删除和全部清除仅作用于音频缓存。全部清除需确认，并报告立即释放的空间。当前正在读取的分片在最后一个读者关闭后删除，正在写入的分片在写完后丢弃。清理仅针对确认时已存在的分片，之后新写入的分片仍可缓存。离线播放若后续需要已被清理的字节，须重新联网获取。
- 多个加载器共享已提交分片。渐进式加载器可能在暂停缓冲后继续持有缺口的写锁，同时访问该缺口的加载器可以直接请求源站，直到缓存分片可用。磁盘写入失败时继续读取上游数据，发现文件丢失或长度不一致时由 Media3 尝试重新读取缺口。

Debug 版的 `SoundLayerCache` 日志记录 HTTP 打开位置、长度、返回码及读取字节数，省略地址和请求头。使用支持 Range 的长音频，先播放并记录已提交分片，跳到远处产生新分片，再回到已提交区间。回跳后对照日志确认已缓存范围未触发新的 HTTP 下载。切走前后可用 `adb shell run-as com.soundlayer.app du -ak no_backup/streaming_audio` 核对文件。再用可完整缓存的短音频验证强制结束后断网重开，通过系统媒体会话和缓存列表核对播放与磁盘状态。

### 平台条款与许可证

本项目是个人使用的实验性 Android 应用。请仅使用有权访问且有权按该方式播放的内容。YouTube 服务条款限制自动访问，其 API 开发者政策另有限制音频分离及后台播放。Bilibili 用户协议规定自动获取服务、内容或数据须事先取得明确书面许可。内容许可与平台授权各自适用。 [YouTube 服务条款](https://www.youtube.com/t/terms) · [YouTube API 开发者政策](https://developers.google.com/youtube/terms/developer-policies/) · [Bilibili 用户使用协议](https://www.bilibili.com/opus/720866757074485248)

SoundLayer 源码采用 [GPL-3.0-only](LICENSE)。Android 封装采用 GPL-3.0，Media3 采用 Apache-2.0。上游 yt-dlp 源码使用 Unlicense。设置底部的「关于 → 开源许可证」提供主要依赖及随包运行时的上游许可入口。预编译包中部分传递组件和构建来源仍待核对。分发 APK 时须随附适用许可证和声明，并按 GPL 要求提供与该 APK 对应的完整源码和构建材料。内置原创音频见文末的 CC0 声明。 [Android 封装许可证](https://github.com/yausername/youtubedl-android/blob/0.18.1/LICENSE) · [yt-dlp 捆绑组件许可证](https://github.com/yt-dlp/yt-dlp/blob/2026.11.23/THIRD_PARTY_LICENSES.txt) · [Apache 与 GPLv3 兼容性](https://www.apache.org/licenses/GPL-compatibility.html)

## 构建与安装

使用 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0。安装 APK 需要 SDK Platform-Tools。最低支持 Android 8.0（API 26）。工程固定使用 Gradle 8.11.1、Android Gradle Plugin 8.9.2、Kotlin 2.1.21、Compose BOM 2025.05.01、Material 3 1.3.2 和 Media3 1.7.1。

可直接在 Android Studio 中打开工程根目录。使用命令行时，先设置 `JAVA_HOME` 与 `ANDROID_HOME`，再在根目录执行构建和安装命令。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug :source-resolver:lintDebug :app:testDebugUnitTest
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r app/build/outputs/apk/debug/app-debug.apk
```

macOS 和 Linux 使用 `./gradlew :app:assembleDebug :app:lintDebug :source-resolver:lintDebug :app:testDebugUnitTest`。缓存回归测试使用 Robolectric、可统计请求的字节源和本地 HTTP 测试服务器，首次运行需下载 Android 测试运行时。

## 复测

1. 安装后断网并打开应用。点击「播放」，确认两种声音同时可辨。分别把每轨拉到 0% 再恢复，确认另一轨音量和系统媒体音量刻度保持原值。
2. 连续播放至少 17 秒，确认两个 8 秒样例各经过两次循环。全局暂停并恢复，确认两轨一起停、一起继续。播放时旋转屏幕，确认音轨数量、滑块值和播放状态一致。
3. 选择一份已保存到本机的 MP3 或 WAV，确认它与两段样例一起播放。再次打开系统选择器并取消，确认原混音恢复。另用一份以音频类型显示的损坏 WAV 或 MP3，确认只在该轨上显示错误，原有轨道继续播放。
4. 先移除一轨，确认其他轨继续。移除所有轨道，确认没有残留声音。添加一轨后播放并返回桌面，确认声音暂停。
5. 解析下方测试音源的文件页，确认标题、作者、许可与时长。点击网络音轨的播放按钮，再点底部「播放」。拖动进度条，分别调整 ASMR 和轻雨音量，回到桌面并锁屏检查共播。用系统媒体控制暂停，确认后台播放和通知结束。也可以用该文件的 HTTPS 直链复测备用入口。
6. 分别解析有权播放的 YouTube 和 Bilibili 单视频，确认标题和时长。播放网络音轨和两个本地样例，拖动网络进度，分别调节网络和本地音量，息屏至少 10 秒，再用系统媒体暂停键检查前台服务是否退出。解析失败时检查错误提示及原平台入口。

复测音源为 Florian Cuny 的《Liftoff》，CC BY 4.0，原文件未修改。 [音频文件页](https://commons.wikimedia.org/wiki/File:Background_music_-_Liftoff.ogg) · [HTTPS 直链](https://upload.wikimedia.org/wikipedia/commons/8/80/Background_music_-_Liftoff.ogg)

7. 播放内置音轨与可用的网络音源，打开侧栏进入设置后再进入关于页。返回混音台，核对播放进度、各轨音量和旋转后的页面状态。用音量滑块与进度条确认横向拖动仍可用。
8. 在有足够空余空间的测试环境中，用受控 HTTPS 音源产生超过 50 MB 的缓存，再调至 50 MB 并确认最久未访问的分片先淘汰。用短音频复测自定义容量、重启后保留设置、「不限制」和缓存条目管理。在有可清理的测试缓存时，播放期间尝试清除，核对提示中的实际释放量及延迟清理结果。低存储保护用测试模拟验证。

此前真机验证覆盖 Bilibili 和 Commons 音源的混音及后台播放，以及 YouTube 音源的解析、播放、跳转和暂停。平台解析能否成功还取决于当前源站响应和客户端环境。

## 内置音频

`rain.wav` 和 `brown_noise.wav` 是为 SoundLayer 合成的原创样例。轻雨由滤波噪声和短促的水滴声构成。棕噪音由积分式低通滤波生成。两者均为 8 秒、44.1 kHz、16 位单声道 PCM WAV，以 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 发布。
