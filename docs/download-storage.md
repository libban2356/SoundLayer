# 下载存储架构

`Download/SoundLayer/` 是 SoundLayer 从 v0.2.2 起长期沿用的默认下载目录。常见主存储卷上对应 `/storage/emulated/0/Download/SoundLayer/`。实现按 Android 存储 API 定位目录。用户可在设置中持久化其他目录的访问授权，或恢复默认。任务创建时保存目标目录，恢复、暂停和重试继续使用同一目标。

- Android 10 及以上在 `MediaStore.Downloads` 中使用相对路径及待发布标记。Android 8 和 9 对默认目录按需请求传统写入权限，完成后通知媒体扫描。自选目录使用 Storage Access Framework 持久化文档树授权，先写临时名称，完成后更名。
- `AudioDownloadTransfer` 继续从已有的临时缓存读取完整数据或复用分片。任务文件独立存放在应用私有目录，可恢复下载。音频验证成功后发布带标题和格式扩展名的文件，复制并检查字节数，再持久化下载记录。下载引用可以是媒体 URI、文档 URI 或兼容旧系统的文件 URI。播放器由 Media3 选择相应的数据源。
- 导出使用系统「创建文档」选择器。系统为同名文件分配新名称，复制过程保留编码及容器。公共存储中的文件也可导出。
- 临时播放缓存继续由 `AudioCacheManager` 管理。临时缓存容量、自动淘汰及手动清理与主动下载记录独立。
- 旧版下载沿用原索引、标题、来源及表示键。迁移成功后持久化新引用，旧副本留至下一次进程启动清理，以便当前进程仍可使用已经打开的引用。迁移失败时保留旧记录和文件。丢失的外部文件在下载库中显示不可用，原链接用于恢复下载。
- 点播 HLS/DASH 沿用离线分片下载。可独立组装并通过播放检查的分片按原容器发布。含多段时间轴或需要多个初始化片段的音轨可能保留应用内的分片格式，此类记录暂时无法作为单个音频文件导出。

Android 行为参考 [共享媒体存储](https://developer.android.com/training/data-storage/shared/media)及[文档选择器和文档树](https://developer.android.com/training/data-storage/shared/documents-files)。
