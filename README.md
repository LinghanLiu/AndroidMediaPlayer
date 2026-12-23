# 4K60 双核测试

[下载 ARM 测试 APK](https://github.com/LinghanLiu/AndroidMediaPlayer/raw/refs/heads/main/dist/AndroidMediaPlayer-debug.apk) · Android 6.0+ · 32 / 64 位 ARM · 调试签名

打开后自动循环播放同一段本地视频。首次启动会将片源解包到应用缓存，需要额外约 37 MB 空间。无需联网或授予文件权限。

| 遥控器 | 操作 |
| --- | --- |
| 右 / 左 | 依次切换 Media3 默认、ijkplayer、Media3 强制异步，反向按左。切换后从头播放 |
| 确认 | 暂停或继续，内核出错时重试 |
| 上 / 下 / 菜单 | 隐藏或显示统计 |
| 返回 | 退出 |

## 在盒子上比较

先将盒子输出设为 2160p60，确认电视输入信息也显示 60 Hz。系统显示模式是 Android 报告的值，可能与实际 HDMI 信号不同。每个模式先预热一轮，再观察五轮。记录盒子型号、固件、显示模式、解码器、卡顿发生时的帧号。片尾 719 回到 0 的间隙请单独记录，循环不保证无缝。

- Media3 显示解码器名称和累计渲染、丢帧计数。建议对比相同时长内的增量。Android 12 以上默认模式可能已经使用异步队列。
- ijkplayer 请求 HEVC MediaCodec，若显示 FFmpeg 软解，请单独记录。解码和输出 fps 来自内核，不能直接换算为 Media3 的丢帧数。
- 两者共用 SurfaceView。统计值均无法证明电视每秒实际显示了 60 个不同画面。关闭信息面板可减少合成干扰。

## 片源与构建

[内置测试片](app/src/main/res/raw/uhd60.mp4) 由 FFmpeg testsrc2 合成，含帧号，HEVC Main 8-bit 3840×2160 60p，720 帧，约 24.5 Mbps，AAC 静音。用于观察运动连续性，不测试 HDR、高码率极限或音画同步。Windows 安装带 libx265 和 drawtext 的 FFmpeg 后可运行 `./tools/generate.ps1` 重新生成。

使用 JDK 17 或 21、Android SDK 36 和 Build Tools 35.0.0。在 local.properties 中设置 sdk.dir 或设置 ANDROID_HOME，运行以下命令。

```powershell
.\gradlew.bat :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n io.github.linghanliu.player/.PlayerActivity
```

预编译包也可直接用 `adb install -r dist/AndroidMediaPlayer-debug.apk` 安装。自行构建的调试签名可能不同。

依赖 [AndroidX Media3 1.11.1](https://github.com/androidx/media) 和 [ijkplayer 0.8.8](https://github.com/bilibili/ijkplayer/tree/k0.8.8)（含 FFmpeg，旧版 AAR 通过阿里云 JCenter 镜像获取）。旧版原生库未验证 16 KB 内存页兼容性。本版本仅用于已知本地片源的真机测试。
