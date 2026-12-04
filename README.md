# SoundLayer 0.1

SoundLayer 是一个 Android 前台混音台。首次打开后点「播放」，即可叠加轻雨和棕噪音。导入使用 Android 系统文件选择器。在播放过程中打开选择器会暂时暂停，返回混音台时继续播放。旋转保留当前音轨、音量和播放状态。切到桌面时暂停，回到应用后可手动继续。

## 构建与安装

使用 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0。安装 APK 需要 SDK Platform-Tools。最低支持 Android 8.0（API 26）。工程固定使用 Gradle 8.11.1、Android Gradle Plugin 8.9.2、Kotlin 2.1.21、Compose BOM 2025.05.01、Material 3 1.3.2 和 Media3 1.7.1。

可直接在 Android Studio 中打开工程根目录。使用命令行时，先设置 `JAVA_HOME` 与 `ANDROID_HOME`，再在根目录执行构建和安装命令。

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug
& "$env:ANDROID_HOME\platform-tools\adb.exe" install -r app/build/outputs/apk/debug/app-debug.apk
```

macOS 和 Linux 使用 `./gradlew :app:assembleDebug :app:lintDebug`。

## 复测

1. 安装后断网并打开应用。点击「播放」，确认两种声音同时可辨。分别把每轨拉到 0% 再恢复，确认另一轨音量和系统媒体音量刻度保持原值。
2. 连续播放至少 17 秒，确认两个 8 秒样例各经过两次循环。全局暂停并恢复，确认两轨一起停、一起继续。播放时旋转屏幕，确认音轨数量、滑块值和播放状态一致。
3. 选择一份已保存到本机的 MP3 或 WAV，确认它与两段样例一起播放。再次打开系统选择器并取消，确认原混音恢复。另用一份以音频类型显示的损坏 WAV 或 MP3，确认只在该轨上显示错误，原有轨道继续播放。
4. 先移除一轨，确认其他轨继续。移除所有轨道，确认没有残留声音。添加一轨后播放并返回桌面，确认声音暂停。

## 内置音频

`rain.wav` 和 `brown_noise.wav` 是为 SoundLayer 合成的原创样例。轻雨由滤波噪声和短促的水滴声构成。棕噪音由积分式低通滤波生成。两者均为 8 秒、44.1 kHz、16 位单声道 PCM WAV，以 [CC0 1.0](https://creativecommons.org/publicdomain/zero/1.0/) 发布。
