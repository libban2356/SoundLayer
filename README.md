# SoundLayer 0.1.0

SoundLayer 是一个 Android 混音台。内置样例、本地音源和网络音源共用一张列表，每条音源可以独立播放、暂停、调音和静音。右下角的播放按钮控制整个混音台，加号可添加本地音源或网络音源。静音时播放进度继续，取消静音时使用当前滑块音量。

项目面向个人环境音和背景音混音。v0.1.0 的目标是让多轨在前台和后台独立播放，并为网络流提供可管理的磁盘缓存。内置轻雨和棕噪音可离线使用。本地音频通过 Android 文档选择器导入。音源、名称、排序、音量和静音设置会保存，下次打开时保持暂停。

版本变更见 [更新记录](CHANGELOG.md)。归档版的 [发布说明](docs/releases/v0.1.0.md) 列出了支持范围和当前限制。

## 界面截图

本版本已有混音台浅色、深色和音源设置弹窗的实机截图，保存在本地验收归档中。公开仓库暂未收录截图。

## 导航与设置

点混音台左上角的菜单按钮，或在主页普通内容区向右滑动，即可打开侧栏。进度条、音量滑块和纵向列表优先响应各自的手势。也可从屏幕左侧边缘向右滑动打开，实际可用区域取决于系统返回手势。主页在菜单顶部，设置在底部。点击遮罩、左滑或按返回键关闭侧栏。设置底部的「关于」显示应用版本、GitHub、项目许可证和已核实的主要第三方许可证入口。

在应用内进入设置或关于时，正在播放的音轨继续播放。设置中的「外观 → 应用主题」可立即切换浅色、深色或跟随系统，重启后恢复所选模式。

按住卡片左上角的六点手柄可拖拽排序。卡片右上角的两点菜单可打开音源设置或删除该音源。音源设置可修改显示名称，网络音源还可直接编辑完整链接。排序、名称、链接、音量及静音状态会在重启后恢复，恢复时各音源保持暂停。

## 网络音源

通过「右下角加号 → 添加网络音源」粘贴有权播放的 YouTube 或 Bilibili 单视频链接并点「解析」。支持常见的视频地址及 `youtu.be`、`b23.tv` 短链，也可使用 Wikimedia Commons 音频文件页、HTTPS 音频直链及扩展名为 `.m3u8` 或 `.mpd` 的 HTTPS 点播清单。解析失败时可从相应卡片重试，受支持的平台可在原页面打开。应用保存用户填写的原始链接。解析器生成的临时流地址和请求头只保留在当前进程。

多个网络音源可同时播放、分别跳转，并与本地音源和内置样例混音。编辑链接时，旧音源继续使用，直到新链接成功解析并解码音频。仅改名时，播放和缓存保持连续。所有类型的音源都可在桌面和锁屏继续播放。系统媒体控制的暂停作用于整个混音台，跳转作用于媒体通知正在显示的网络音源。

## 技术栈与架构

- `:app` 使用 Kotlin、Jetpack Compose 和 Material 3。混音、源配置、缓存和主题各自管理。Compose 读取播放状态。拖拽排序、换主题和编辑草稿可在播放器运行时执行。
- `MixerPlaybackService` 持有 `MixerEngine`，按音源分配 Media3 ExoPlayer。整组共享音频焦点，各播放器分别设置增益。有播放意图时使用 `mediaPlayback` 前台服务和系统媒体会话。失去焦点或耳机拔出时暂停。

- `:source-resolver` 提供独立的解析接口和 yt-dlp 适配器。应用通过原有的 `NetworkSourceController` 调度解析，Media3 ExoPlayer 继续负责播放、Range 跳转与逐轨音量。平台解析设有 45 秒超时，取消时中断 Android 封装的阻塞调用。
- Android 封装固定为 Maven Central 的 `io.github.junkfood02.youtubedl-android:library:0.18.1`。APK 打包 Python、yt-dlp、EJS 和 QuickJS。解析只取单视频的渐进式 HTTPS M4A 或 WebM 音频，播放无需安装 FFmpeg 或 aria2c。保留来源所需的 User-Agent、Referer、Origin 等公共请求头。播放器自行管理 Range 请求。直播、播放列表、仅有分段或视频流的结果以及需要 Cookie、登录、付费、DRM 或地区访问授权的内容不在支持范围内。 [封装源码和集成说明](https://github.com/yausername/youtubedl-android/tree/0.18.1)
- 解析模块打包 yt-dlp 官方 `2026.11.23` 的 Python zipapp，内含 EJS `0.8.0`。应用首次使用新版载荷时替换封装的旧副本，运行时无需下载更新。对应文件是 `source-resolver/src/main/res/raw/ytdlp`，SHA-256 为 `e8665ed64d6b9172773e812f891fb707a0cb1ee8d9ef4fc1acb00cabee4c5256`。升级时应同步更新解析模块中的载荷版本。 [yt-dlp 发行版与源码](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.11.23) · [EJS 0.8.0 源码](https://github.com/yt-dlp/ejs/tree/0.8.0)
- 临时 CDN 地址可能过期。遇到 401、403、404、410 或未能按 EOF 处理的 416，播放器尝试通过已有解析器刷新已知来源，从出错位置继续。表示版本一致时，新地址复用已有分片。检测到缓存长度或容器不一致时，当前音源尝试直连源站，保留其他音源可能在读取的共享分片。平台响应、YouTube EJS 兼容性和站点限流都会影响解析。更新封装时需核对 yt-dlp、EJS、QuickJS 和 Python 的版本配合，并复测两站、原生 ABI 及 16 KB 页设备。 [yt-dlp EJS 说明](https://github.com/yt-dlp/yt-dlp/wiki/EJS) · [Android 16 KB 页要求](https://developer.android.com/guide/practices/page-sizes)

### 音频缓存

- `AudioCacheManager` 在进程内共享一个 Media3 `SimpleCache`，通过 `StandaloneDatabaseProvider` 持久化索引。媒体分片保存在应用专用目录 `no_backup/streaming_audio`，无需公共存储权限。下载的数据按约 1 MiB 切片，已提交的分片在应用关闭、进程终止及设备重启后仍可复用。强制结束进程时，当前尚未提交的分片可能需要重取。
- `CacheDataSource` 先读取已缓存的字节区间，再向服务器请求缺失数据。来源支持 Range 时，前后跳转可只下载缺口。服务器忽略 Range 并返回 200 时，Media3 从响应开头跳过所需字节，远距离首次跳转可能更慢，也可能重复传输跳过的字节。
- YouTube、Bilibili 的缓存标识包含平台、媒体 ID、分 P 对应的 ID 或 CID、格式、编码参数和可获得的版本信息。Commons 使用文件 SHA-1。普通直链按完整 URL（去掉片段标识）计算哈希。未知直链的查询参数可能区分实际资源，因此更换其签名 URL 可能生成新条目。已知内容长度变更时，缓存会按新版本重新加载。普通直链在相同地址原地替换且长度一致时，可通过删除该条目强制取回新版本。
- 渐进式音频完整缓存后可通过原链接离线打开。需要解析的平台音源在离线时可通过此前成功解析的相同原页面链接尝试读取缓存。部分缓存的文件须具备解封装所需的头部、索引和目标区间。
- 直链 HLS/DASH 按各媒体段的完整地址和字节区间缓存。在线时优先重新获取清单，连接失败时尝试本地副本。未重定向且小于 512 KiB 的 HLS 主清单、已结束的 HLS 媒体清单及静态 DASH 清单可从磁盘离线重开。离线所选轨道所需的清单、初始化段和媒体段都须留在缓存中。清单保存在应用专用缓存目录，可能包含源站给出的分段地址。分段条目显示磁盘占用，完整性需结合实际选轨判断。解密密钥不写入磁盘，直播、DRM 和需要登录的来源不在支持范围内。使用变化的分段签名地址或重定向清单时，离线复用受限。
- `DefaultLoadControl` 独立管理内存缓冲，播放时目标约 60 秒，并考虑 12 MiB 的分配目标。暂停时最多尝试额外加载至约 15 秒。仅 Wi-Fi 额外预缓冲启用时，非 Wi-Fi 播放路径也使用约 15 秒的目标。单次媒体段读取或格式探测可能跨过目标。进度条的主色、浅色和灰色分别表示播放位置、播放器可用的缓冲和待加载部分。磁盘中可能存在其他非连续区间，界面只在设置中显示其占用及可判定的完整状态。
- 通过「侧栏 → 设置 → 音频缓存」查看已提交分片的真实占用、开关自动写入或管理单条缓存。关闭自动写入后仍可读取已有缓存。占用仅统计已提交分片，SQLite 索引和写入中的临时文件另占空间。播放进度条继续展示播放器的时间缓冲。
- 首次安装及没有有效容量配置时默认 200 MB。可选 50、100、200、500 MB，1、2、5 GB，自定义正整数 MB 或 GB，以及「不限制」。旧版保存的容量会保留。容量采用二进制换算，1 KB = 1,024 字节，1 MB = 1,024 KB，1 GB = 1,024 MB。
- 降低上限后，同一缓存会按分片最近使用时间执行淘汰。正在读取的分片在文件关闭前保留，写入中的临时分片在提交前单独保留。读取释放后会再次检查上限。受保护资源可能使占用暂时超出上限。
- 「不限制」停用固定容量淘汰。所有容量模式在每个新分片写入前都检查可用空间，并为设备保留至少 256 MB 余量及本应用其他在途分片的空间。如果不足，当前请求仍可从源站播放并读取已有缓存。后续请求在空间恢复时可重新写入。存储余量以写入前的检查为准，其他应用的同时写入由 Android 管理。
- 单条删除和全部清除仅作用于音频缓存。全部清除需确认，并报告立即释放的空间。当前正在读取的分片在最后一个读者关闭后删除，正在写入的分片在写完后丢弃。清理仅针对确认时已存在的分片，之后新写入的分片仍可缓存。离线播放若后续需要已被清理的字节，须重新联网获取。
- 多个加载器共享已提交分片。渐进式加载器可能在暂停缓冲后继续持有缺口的写锁，同时访问该缺口的加载器可以直接请求源站，直到缓存分片可用。磁盘写入失败时继续读取上游数据，发现文件丢失或长度不一致时由 Media3 尝试重新读取缺口。

Debug 版的 `SoundLayerCache` 日志记录 HTTP 打开位置、长度、返回码及读取字节数，省略地址和请求头。使用支持 Range 的长音频，先播放并记录已提交分片，跳到远处产生新分片，再回到已提交区间。回跳后对照日志确认已缓存范围未触发新的 HTTP 下载。切走前后可用 `adb shell run-as com.soundlayer.app.test du -ak no_backup/streaming_audio` 核对文件。再用可完整缓存的短音频验证强制结束后断网重开，通过系统媒体会话和缓存列表核对播放与磁盘状态。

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

Debug 包为 `com.soundlayer.app.test`，桌面显示「SoundLayer 测试版」。Release 包为 `com.soundlayer.app`，可与测试版同时安装。两版独立保存音源、设置和缓存。需要覆盖升级稳定版时，使用同一签名证书签署 Release APK。

归档版本号为 `0.1.0`，`versionCode` 为 `1`。这是当前安装基线，后续发布应递增 `versionCode`。使用 Gradle 的 `:app:assembleRelease` 构建 Release。项目未在 Gradle 中配置生产签名，输出的 `app-release-unsigned.apk` 须用适用于对应分发渠道的证书签名后才可安装。拿到已签名的 `SoundLayer-v0.1.0.apk` 后，可在 Android 上打开 APK，或用 `adb install -r SoundLayer-v0.1.0.apk` 安装。同包名覆盖升级须匹配已安装版本的签名证书。

## 已知问题与限制

- 平台解析依赖站点响应、临时地址、限流和随包解析运行时。真实临时地址自然到期及 YouTube 息屏续播仍待补测。直链同地址、同长度更新时，可删除对应缓存条目后重新读取。
- 离线播放取决于缓存完整性和容器索引。HLS、DASH 还依赖清单及所选轨道的初始化段和媒体段。播放中受保护的分片可能使缓存暂时超过容量上限。
- 部分预编译传递组件的再分发声明和对应构建材料仍需核对。不同 ABI、16 KB 内存页设备、长列表边缘拖拽及真机缓存满额场景的覆盖仍待补齐。

## 复测

1. 安装后断网并打开应用。播放轻雨，确认棕噪音仍暂停、全局按钮显示暂停。播放棕噪音，逐轨调整音量，分别暂停和恢复。连续播放超过两个样例的循环长度，检查循环和实际听感。
2. 用加号打开系统文件选择器并导入本地 MP3 或 WAV。确认已有音源继续播放，新音源可独立启动。播放时重启应用，确认导入的文件仍可打开且各轨恢复为暂停。删除导入的音源后，用系统文件管理器确认原文件仍在。
3. 添加两个可用网络音源并与本地音源同时播放。分别拖动进度、静音并检查进度仍推进，静音期间调整音量后恢复。确认全局暂停保留两条网络音源的进度，单轨错误或删除不会停止其他音源。
4. 用六点手柄跨类型拖拽，检查边缘自动滚动、卡片交互和播放连续性。重启核对顺序、名称、音量和静音。用两点菜单打开设置，检查不同音源的字段、键盘避让、取消及保存。
5. 在播放中仅改名、再换用有效链接，确认改名时进度连续，换链时只有对应音源重新加载。换用无法播放的链接，核对错误提示和原音源保留。
6. 分别解析有权播放的 YouTube 和 Bilibili 单视频，确认标题、时长和进度。切到桌面并锁屏检查混音，用系统媒体控制暂停。用 Commons 和 HTTPS 直链交叉复测。

复测音源为 Florian Cuny 的《Liftoff》，CC BY 4.0，原文件未修改。 [音频文件页](https://commons.wikimedia.org/wiki/File:Background_music_-_Liftoff.ogg) · [HTTPS 直链](https://upload.wikimedia.org/wikipedia/commons/8/80/Background_music_-_Liftoff.ogg)

7. 播放内置和网络音源，通过侧栏进入设置及关于，再返回混音台。切换应用主题并核对混音台、菜单、对话框、缓存页和系统栏的配色。验证跟随系统和手动指定模式，重启确认主题持久化。切换期间核对播放、进度和各轨音量。
8. 在有足够空余空间的测试环境中，用受控 HTTPS 音源产生超过 50 MB 的缓存，再调至 50 MB 并确认最久未访问的分片先淘汰。用短音频复测自定义容量、重启后保留设置、「不限制」和缓存条目管理。在有可清理的测试缓存时，播放期间尝试清除，核对提示中的实际释放量及延迟清理结果。低存储保护用测试模拟验证。

此前真机验证覆盖 Bilibili 和 Commons 音源的混音及后台播放，以及 YouTube 音源的解析、播放、跳转和暂停。平台解析能否成功还取决于当前源站响应和客户端环境。

## 内置音频

`rain.wav` 和 `brown_noise.wav` 是为 SoundLayer 合成的原创样例。轻雨由滤波噪声和短促的水滴声构成。棕噪音由积分式低通滤波生成。两者均为 8 秒、44.1 kHz、16 位单声道 PCM WAV，以 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 发布。
