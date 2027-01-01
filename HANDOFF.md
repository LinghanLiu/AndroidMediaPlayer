# 智播系统（AndroidMediaPlayer）项目交接文档

> **用途**：供后续新对话 / 新协作者快速接手本项目。阅读本文档即可掌握硬件环境、构建部署方式、代码架构、近期进度、已踩过的坑与下一步工作重心。  
> **最后更新**：2026-12-31  
> **当前分支**：`feat/frame-sync-split-blending`（基线 `main = 2c1c542`，已完成阶段 1–4、系统级旋转、投影融合 UI 重构及 Mali-450 FP24 纹理精度与帧率专项优化）

---

## 1. 项目概览与环境信息

| 项目项 | 详情 |
| --- | --- |
| **应用名称** | 智播系统（**平台签名系统级应用**，`debug`/`release` 均使用 `signingConfigs.platform` -> `app/platform.jks` 自动签名） |
| **系统级权限** | 已具备 ROM 平台签名，拥有 `CONFIGURE_WIFI_DISPLAY`（原生 Miracast）、`NETWORK_SETTINGS` / `OVERRIDE_WIFI_CONFIG`（原生 Wi-Fi 配网）、`TETHER_PRIVILEGED`（热点）、`INSTALL_PACKAGES`（静默 OTA 升级）、`REBOOT`、`WRITE_SECURE_SETTINGS`、`FORCE_STOP_PACKAGES` 等系统签名权限；直接 `adb install -r` 覆盖安装即可，**严禁改回普通 debug 签名** |
| **包名 (`applicationId`)** | `io.github.linghanliu.player.v1httpc08` |
| **活跃工作区 (Git Worktree)** | `D:\Unity\Project\AndroidMediaPlayer\.worktrees\v40-simple-http` |
| **Git 分支 / 远程** | `feat/frame-sync-split-blending` -> `https://github.com/LinghanLiu/AndroidMediaPlayer.git` |
| **目标硬件** | Rockchip **RK3528** 电视盒子（Rooted Android 13 / API 33，64-bit `arm64-v8a`） |
| **GPU / 2D 引擎** | **Mali-450 MP**（仅支持 8-bit 纹理采样，不支持 10-bit `nv12_10`）+ **RGA2 Enhanced** (`rga2 core 4 v3.7.93215`, `/dev/rga`, `RK_IOMMU`) |
| **无线网卡** | AIC8800 单射频 Wi-Fi（2.4G / 5G，注意 2.4G/弱信号下易跌落到 MCS1 导致吞吐暴跌） |
| **盒子 ADB 地址** | 有线 `eth0`: `192.168.1.11:5555`（优先使用，速度快）；无线 `wlan0`: `192.168.2.37:5555` |

---

## 2. 构建、编译与部署命令

### 2.1 编译 APK（Gradle，需带完整 Lab 参数）
在 PowerShell 中执行（注意：如果运行在受限沙箱环境，Gradle 构建与 ADB 命令需在允许网络/本机访问的环境中执行）：
```powershell
$env:JAVA_HOME = 'D:\Unity\Project\AndroidMediaPlayer\.build-tools\jdk17\jdk-17.0.21.1+2'
$env:ANDROID_HOME = 'D:\Unity\Project\AndroidMediaPlayer\.build-tools\android-sdk'
Set-Location 'D:\Unity\Project\AndroidMediaPlayer\.worktrees\v40-simple-http'
.\gradlew.bat :app:assembleDebug -PampDirectHttpsLab=true -PampBootWebLab=true -PampExistingDeveloperDevice=true -PampDedicatedHome=true --offline --no-daemon --console=plain
```
产物路径：`app\build\outputs\apk\debug\app-debug.apk`

### 2.2 编译 Native 10-bit RGA2 桥接库 (`libamprga.so`)
源码：`app/src/main/cpp/amp_rga_jni.c`  
输出：`app/src/main/jniLibs/arm64-v8a/libamprga.so`  
使用本机 Unity 自带的 Android NDK 编译：
```powershell
& 'D:\Unity\Editor\2021.3.39f1\Editor\Data\PlaybackEngines\AndroidPlayer\NDK\toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android29-clang.cmd' `
  -shared -fPIC -O2 -Wall -Wextra `
  'D:\Unity\Project\AndroidMediaPlayer\.worktrees\v40-simple-http\app\src\main\cpp\amp_rga_jni.c' `
  -landroid -llog -ldl `
  -o 'D:\Unity\Project\AndroidMediaPlayer\.worktrees\v40-simple-http\app\src\main\jniLibs\arm64-v8a\libamprga.so'
```

### 2.3 ADB 安装与启动
```powershell
$adb = 'D:\Unity\Project\AndroidMediaPlayer\.build-tools\android-sdk\platform-tools\adb.exe'
& $adb connect 192.168.1.11:5555
& $adb -s 192.168.1.11:5555 install -r 'D:\Unity\Project\AndroidMediaPlayer\.worktrees\v40-simple-http\app\build\outputs\apk\debug\app-debug.apk'
& $adb -s 192.168.1.11:5555 shell am start -n io.github.linghanliu.player.v1httpc08/io.github.linghanliu.player.PlayerActivity
```

---

## 3. 代码架构与核心模块索引

源码根目录：`app/src/main/java/io/github/linghanliu/player/`

### 3.1 播放控制与解码
- `PlaybackController.java`：总控播放状态机（本地播放列表、DLNA/AirPlay 远程流、静图/欢迎词、IjkPlayer 与同步播放器切换、10-bit RGA2 桥接启用与销毁、远程图片原地刷新 `presentRemoteStill`）。
- `RemoteImageLoader.java`：基于 OkHttp 4.12（Keep-Alive 连接池、双网卡 `SocketFactory` 路由绑定、256KB 首包探测 + 4 线程 Range 并发分片下载、HTTP 416 自动回退普通 GET、即时取消）+ `AndroidStillImageDecoder` 主解码（Glide 4.16 特殊格式兜底）的远程图片拉取与解码模块（无内存缓存，按用户要求直拉直显）。
- `HttpIjkDataSource.java`：IjkPlayer 自定义远程流数据源，支持 HTTP/HTTPS 302 跳转、HLS `.m3u8`、双网卡路由绑定、Range 分片/416 回退与后台线程异步关闭连接。
- `AndroidStillImageDecoder.java`：4K UHD 静图解码器（最高 `3840×2160` 精确缩放，支持 `decodeBytes(byte[], mime)` 零磁盘 I/O 内存解码与 `RGBA_F16` -> `ARGB_8888` 标准化）。
- `RkRga10BitBridge.java` + `app/src/main/cpp/amp_rga_jni.c`：RK3528 硬件 10-bit (`NV12_10`) -> RGA2 转换桥接器（`yuv2rgb_mode = 3` @ offset `274`）。
- `SyncMediaCodecPlayer.java`：面向多机同步的低延迟硬件解码播放器。

### 3.2 投屏与直播接收
- `MiracastSinkManager.java` / `MiracastRtspSink.java` / `MiracastTsDecoder.java`：平台签名原生 Miracast Sink（1080p60 High Profile + AAC），支持在 DLNA/AirPlay 活跃投屏期间自动暂停 P2P Listen（规避 AIC8800 单射频跳频），停止投屏 20 秒后自动恢复。
- `DlnaCastReceiver.java`：基于 jUPnP 的 DLNA 接收端，支持 3 秒网络变化自动重绑、DIDL `albumArtURI` 缩略图解析、`SetAVTransportURI` 图片立即拉取（不等延迟 `Play`）、URI 去重防并发重复下载。
- `AirPlayReceiver.java`：AirPlay 接收端。
- `NdiDiscoveryManager.java` / `NdiLivePlayer.java` / `NdiNative.java`：NDI 发现与实时播放。
- `ScreenCastManager.java`：投屏会话统一协调。

### 3.3 投影融合与 OpenGL 渲染
- `ProjectionGlView.java`：面向 ARM Mali-450 MP 深度优化的 OpenGL ES 2.0 投影几何变形 + 边缘融合视图。采用 **Utgard FP24 直接纹理采样**（静态图/欢迎词使用顶点 FP32 逆雅可比 4 点偏移 + 4 路 FP24 直接采样 Mode D+；视频使用零前置分支 FP24 直接采样）、支持「网格密度」低/中/高 3 档与未变形 2 三角形 `vboQuad` 快速通道、可选「边缘抗锯齿」无导数零损耗着色器变体、GPU UV 纵横比适配 (`buildAspectUvMatrix`，Stretch-to-Fill / Contain 不动网格) 与 Surface 重置 (`resetVideoSurface`)。
- `ProjectionConfig.java` / `ScalableMeshParser.java` / `ClusterProjectionChannel.java`：融合配置、网格解析、多机投影通道。
- `DisplayGeometry.java` / `CrossfadeGeometry.java` / `V1Crossfade.java`：显示几何与转场。

### 3.4 多机同步与局域网发现
- `MultiBoxSync.java`：多机同步核心逻辑（**下一阶段主要开发方向**）。
- `LanDiscoveryManager.java`：局域网设备发现。

### 3.5 Web 控制台、OSD 与系统配网
- `V1HttpHost.java` / `BootWebService.java` / `app/src/main/assets/` (`control.css` 等)：内置 Web 控制台与静态资源。
- `PlayerActivity.java` / `OsdMenuOverlay.java`：主 Activity、遥控器 OSD 菜单、暗色毛玻璃风格配网与 Wi-Fi 密码弹窗。
- `NetworkSetupManager.java` / `EmergencyApManager.java` / `DeviceSystemManager.java`：原生 Android 13 `WifiManager.connect(...)` 配网、应急热点与系统管理。

---

## 4. 本轮已完成并验证的改动（相对 `b28f46e`）

以下改动均已在 RK3528 真机上编译安装并验证通过：

1. **原生 Wi-Fi 配网 + OSD 网卡开关/断开 + 界面优化**
   - `NetworkSetupManager.java` & `PlayerActivity.java`：改用平台签名原生 `WifiManager.connect(WifiConfiguration, ActionListener)`；OSD 网络设置弹窗重绘为暗色毛玻璃风格，并新增**有线 (`eth0`) 开关、Wi-Fi (`wlan0`) 开关、Wi-Fi 断开并忘记**控制（顶部网卡卡片及已连接热点点击均可操作）。
2. **Web 控制台交互升级**
   - `app/src/main/assets/` (`index.html`, `playlist.html`, `library.html`, `control.js`, `control.css`)：
     - 移除“上传入库”提交按钮，选择或拖拽文件后自动立即上传。
     - 新增素材库**重命名**功能（后端 `MediaPlaylistStore.renameMedia` + `PUT /api/v1/media/{id}`，原子替换记录并保持 `mediaId` 与文件扩展名不变，播放列表自动同步显示新名称）。
     - 将全站 12 处浏览器原生 `prompt()`/`confirm()` 替换为统一暗色毛玻璃 UI 弹窗（`#uiDialogModal`），并收紧非投影弹窗尺寸，仅保留投影融合对话框为大尺寸。
     - 修复欢迎词素材库第 4 列对齐问题。
3. **16-bit PNG (`RGBA_F16`) 修复 & 投影融合 GPU UV 纵横比适配（不动网格）**
   - `AndroidStillImageDecoder.java` & `ProjectionGlView.java`：将 16-bit PNG 解码输出统一归一化为 sRGB `ARGB_8888`，解决 Mali-450 OpenGL ES 2.0 上传 `RGBA_F16` 纹理报 `GL_INVALID_VALUE (0x501)` 黑屏问题；纵横比适配完全通过 GPU `uStMatrix` UV 坐标实现，不修改投影网格几何形状。
4. **RK3528 10-bit HEVC 硬解 RGA2 桥接 & HEVC 4:4:4 兼容**
   - 新增 `app/src/main/cpp/amp_rga_jni.c`、`app/src/main/jniLibs/arm64-v8a/libamprga.so`、`RkRga10BitBridge.java`。
   - 修复 `yuv2rgb_mode = 3` 结构体偏移为 **`274`**（解决 10-bit 色彩偏淡），全部 3 个 10-bit 测试视频均恢复纯正色彩且 60fps 稳定硬解。
   - 扩大 RGA2 桥接范围至**所有 10-bit HEVC（无论是否开启投影融合）**，彻底解决 10-bit 竖屏视频在 `SurfaceView` / GPU 合成 / scrcpy 下黑屏问题；HEVC RExt 4:4:4 (`profile=4`) 自动回退 FFmpeg 软解；修复 `setSurface()` 对已播完视频错误保存末尾进度导致 0 帧秒结束的 bug。
5. **DLNA 投屏全面优化（视频 + 照片）**
   - `MiracastSinkManager.java` / `ScreenCastManager.java` / `V1PlaybackPorts.java`：DLNA/AirPlay 活跃期间暂停 Miracast P2P Listen，避免 AIC8800 单射频跳频降速，停止 20 秒后恢复。
   - `RemoteImageLoader.java` & `app/build.gradle`：引入 `okhttp:4.12.0` 与 `glide:4.16.0`，实现 OkHttp Keep-Alive 连接池 + 双网卡 Socket 绑定 + 4 线程 Range 分片并发下载 + HTTP 416 自动回退普通 GET；主解码路径采用原生 `AndroidStillImageDecoder.decodeBytes()`（较 Glide 缩放解码提速 2–8 倍），并按用户要求**移除图片内存缓存**；实测盒子侧总耗时：小图（200–850KB）`100–217ms`、中图（3.8–4.8MB）`500–983ms`、大图（9.6–11.9MB）`1.26–1.51s`。
   - `DlnaCastReceiver.java` & `PlaybackController.java`：收到图片 `SetAVTransportURI` 立即开始拉取并显示（省去手机延迟发 `Play` 的等待）；新增 `presentRemoteStill()` 图片原地替换绘制（不再销毁重建 `SurfaceView`）；竖屏投屏视频按融合状态自动处理 `mediacodec-auto-rotate` 与 GL UV 旋转。
   - `HttpIjkDataSource.java`：修复 `closeCurrentStream()` 在主线程关闭流触发 `NetworkOnMainThreadException` 导致视频播放失败的问题。
6. **盒子温控与系统精简（设备端操作记录）**
   - 通过 `pm disable-user --user 0` 禁用 `cn.socketserver.box`、`com.google.android.gms`、`com.android.vending`，SoC 温度从 `79.4 °C` 降至 `63.1 °C`，空闲 CPU 从 `94%` 提升至 `275%`。

---

## 5. 关键技术结论与避坑指南（必读）

### 5.1 RK3528 + Mali-450 播放 10-bit HEVC 的底层限制
- **现象**：开启投影融合 (`ProjectionGlView`) 时，10-bit HEVC 播放黑屏；关闭融合时正常。
- **根因**：`c2.rk.hevc.decoder` (`libmpp.so`) 对 10-bit 流固定输出 Rockchip 私有格式 `nv12_10` (`HAL_PIXEL_FORMAT = 0x17`，1920 宽对应的打包字节 stride 为 `2816`，`h = 1080`，总大小 6,082,560 字节)。关闭融合时 VOP2 硬件图层可直接显示；开启融合时需经 Mali-450 采样，而 Mali-450 不支持 `nv12_10`（日志报 `mali_so: to map nv12_10 'buffer' to a dummy_mali_image`）。
- **为什么 NDI 能播 10-bit**：NDI SDK 走的是 CPU/软件解码转成 8-bit 帧再上屏，并未让 Mali-450 采样 `nv12_10`。
- **当前方案**：`MediaCodec (c2.rk.hevc.decoder)` -> `ImageReader(PRIVATE, USAGE_GPU_SAMPLED_IMAGE)` -> `RkRga10BitBridge` -> `libamprga.so` 调用 `/dev/rga` (`RGA_BLIT_SYNC = 0x5017`) 硬件转为 8-bit -> 输出到 `ProjectionGlView` Surface。

### 5.2 `/dev/rga` (`RGA_BLIT_SYNC = 0x5017`) 已反汇编验证的 ABI
以下参数已直接对照盒子上的 `/vendor/lib64/librga.so` 验证通过：
- `offset 0`: `render_mode = 0` (bitblt)
- `offset 8..63` (`src`): `yrgb_addr = dma_fd`, `uv_addr = 0`, `format = 0x20` (`RK_FMT_YCBCR_420_SP_10B`，**切勿用 `0xa`/`0xc`/`0x18`**), `act_w = 1920`, `act_h = 1080`, `vir_w = 2816`（字节 stride）, `vir_h = 1080`（**必须用 `desc.height` 而非 16 对齐后的 `1088`，否则超缓冲区大小报 `EINVAL`**）
- `offset 64..119` (`dst`): `yrgb_addr = 0`, `uv_addr = (uint64_t)out.bits`, `format = 0x0` (`RGBA_8888`)
- `offset 274`: `yuv2rgb_mode = 3`（BT.709 limited -> RGB full，**已通过反汇编 `NormalRgaSetBitbltMode` 和 `rga2_reg` 内核日志验证为偏移 `274`，而非 `304`；`304` 实际是 `alpha_rop_mode`**）
- `offset 280`: `mmu_en = 1`, `offset 296`: `mmu_flag = ((2<<4)|1|(1<<8)|(1<<10)|(1U<<31))`
- `offset 304`: `alpha_rop_mode = 0`

### 5.3 为什么 `/vendor/etc/public.libraries.txt` 没能解锁 `dlopen("librga.so")`
已在盒子 `/vendor` overlayfs 下写入了 `/vendor/etc/public.libraries.txt`（包含 `librga.so`），但 Android 13 的 `linkerconfig` 在开机极早期、`/vendor` overlay 挂载前就已生成命名空间配置，因此 `classloader-namespace` 仍会拦截 `dlopen("/vendor/lib64/librga.so")`。目前 `amp_rga_jni.c` 直接走 `/dev/rga` (`crw-rw-rw-`) 即可绕开该限制稳定运行。

### 5.4 `ANativeWindow_lock` 导致的二次播放 `-22` 错误
RGA2 写入 `ProjectionGlView` Surface 时调用了 `ANativeWindow_lock`（绑定为 `NATIVE_WINDOW_API_CPU`），若结束后不重建 `SurfaceTexture/Surface`，下一次 `MediaCodec` 绑定该 Surface 会报 `nativeWindowConnect returned an error: Invalid argument (-22)`。已在 `PlaybackController` 退出 RGA 会话时调用 `ProjectionGlView.resetVideoSurface()` 解决。

### 5.5 60fps 推送卡顿的真实原因
此前测试 `test_hevc_10bit_60fps.mp4` 出现明显卡顿，经排查**不是解码问题**（`c2.rk.hevc.decoder` + RGA2 稳定 ~25ms/帧），而是当时盒子 `wlan0` 跌落到了 `34.4 MBit/s (MCS 1)`，`adb pull` 仅 `0.1 MB/s`，导致 30MB/15s 的高码率视频频繁触发 `FFP_MSG_BUFFERING`（卡顿 10–18 秒）。接回有线网 `eth0 (192.168.1.11)` 后即可消除网络瓶颈。

### 5.6 Mali-450 MP (Utgard) 着色器编写铁律（实机验证）
- **实机精度探测（`glGetShaderPrecisionFormat`）**：`GL_RENDERER = Mali-450 MP`，`GL_VERSION = OpenGL ES 2.0`，`MAX_TEX = 4096`，`MAX_VARYING_VEC = 12`；顶点着色器（VS）为完整 23-bit FP32，片元着色器（FS）仅为 10-bit FP16（`HIGH_FLOAT = 0`，**严禁在片元着色器无条件写 `precision highp float;`**，必须用 `#ifdef GL_FRAGMENT_PRECISION_HIGH` 保护，否则编译失败黑屏）。
- **保持 Utgard FP24 Direct Texture Lookup 快速路径**：
  - 片元着色器中若将 `varying vec2 vTex` 拷贝至临时变量、在采样前加 `if (uv.x < 0.0 ...)` 分支或做 `dFdx/clamp` 运算，Mali-450 会退回 10-bit FP16 依赖采样，在 1080p 右半屏产生 ~1.88px 周期性阶梯锯齿。
  - **正确写法**：将所有矩阵变换与偏移计算放进 VS（FP32），FS 直接执行 `texture2D(uTex, vTex)`（或 4 路直接 varying `vTex0..vTex3`），越界裁黑用采样后的 `step(-0.0005, vTex.x) * ...`（带 `±0.0005` 浮点容差防止吃掉最外侧 1px 边框）。
- **VS / FS 同名 uniform 精度一致**：OpenGL ES 2.0 链接器要求 VS 与 FS 中同名 uniform 精度一致；`VERT_SHADER` 中声明为 `uniform highp mat4 uStMatrix;` 后，FS（`FRAG_BODY`）必须使用独立名称 `uFragStMatrix`，否则报 `L0010 Uniform 'uStMatrix' differ on precision`。
- **视频热路径禁开无谓导数**：开启 `GL_OES_standard_derivatives` 并调用 `fwidth()` 会增加每像素 ALU 开销；通过拆分无导数/带边缘抗锯齿两套着色器变体，确保默认关闭「边缘抗锯齿」时 4K60 视频 0 额外损耗且四边像素完整。

---

## 6. 当前遗留问题与下一步计划

### 已解决：10-bit RGA2 色彩偏淡与 HEVC 4:4:4 黑屏
- **10-bit 色彩偏淡已彻底解决**：通过反汇编 `/vendor/lib64/librga.so` 的 `NormalRgaSetBitbltMode` 并结合内核 `/sys/kernel/debug/rkrga/debug` 日志确认，`yuv2rgb_mode` 正确偏移为 **`274`**（原 `304` 实为 `alpha_rop_mode`，导致 RGA2 实际以 `yuv2rgb_mode = 0` 运行）。改为 `offset 274 = 3` 后，`rga2_reg` 确认 `yuv2rgb mode is 3`，3 个 10-bit 测试视频均恢复纯正饱和色彩，且 `test_hevc_10bit_60fps.mp4` 稳定 60fps 硬解。
- **HEVC 4:4:4 (`profile=4`) 黑屏已解决**：RK3528 `rkvdec` 硬件不支持 HEVC RExt 4:4:4，`PlaybackController.selectCodecForSurface` 对 `profile == 4` 返回 `null` 交由 FFmpeg 软解，`test_hevc_444_8bit.mp4` 和 `test_hevc_444_10bit.mp4` 均正常出画面且色彩准确。

### 后续核心主线（`feat/frame-sync-split-blending` 已完成 4 阶段基础落地）
1. **阶段 1 · 帧级同步核心 + PC 联调模拟器**：
   - `MultiBoxSync.java`：两阶段首帧同步栅栏（`PREPARE` → `READY` → `GO @ Epoch`，180ms 未来 VSync 锚点 + 3 连发广播 + 1200ms 兜底）、16 样本最小 RTT 滤波（500ms ping）、心跳携带实时 `dur` 与 `mk`。
   - `SyncMediaCodecPlayer.java` & `PlaybackController.java`：Frame 0 解码挂起等待栅栏、确定帧周期 `exactCycleUs` 零冲刷无缝真循环（单机与多机同步全覆盖：单曲循环、指定循环指向自己、返回首项指向自己、单条目列表循环均自动走零冲刷硬解管线，4K30 HEVC 实测接缝 0 丢帧/0 黑闪）、仅 Master 出声（Slave 静音）、内置 10-bit HEVC RGA2 桥接与全模式 Surface 重置（彻底修复关闭融合后 10-bit 切 H.264 退软解 `-22` 问题）、图片/欢迎词混排同步栅栏与倒计时；新增欢迎词与 NDI 时长配置（默认 `-1` 无限）。
   - `tools/pc_sync_sim.py` + `test_media/test_sync_frame_counter_30fps_10s.mp4`：PC 可视化同步从机模拟器（实测有线 RTT ~2ms，GO 提前量 ~172ms）。
2. **阶段 2 · 全场景 4 朝向旋转 + 统一拼接/融合拓扑**：
   - `ProjectionConfig.java` / `ProjectionGlView.java` / `PlayerActivity.java`：单机/无融合拼接/投影融合统一支持 `0°/90°/180°/270°` 旋转（`needsGlPipeline()` 自动路由平面 GPU 管线）。
   - `V1PlaybackPorts.java` & Web 后台：支持无融合拼接屏（场景 1）与投影融合（场景 2）切换、每条横向/纵向接缝独立调节重叠区（`px` / `%` 切换）及每屏独立旋转，像素级自动计算总分辨率、裁切框与融合带。
3. **阶段 3 · Master 单点分发（零 OOM 流式传输 + 列表同步）**：
   - `ClusterProjectionChannel.java` / `V1PlaybackPorts.java` / `Routes.java`：新增 TCP `48903` 64-bit 流式媒体传输协议（`MEDIA_PUT_STREAM`）、`MEDIA_LIST`（SHA-256 秒传去重）与 `PLAYLIST_SYNC`，提供 `POST /api/v1/cluster/sync-all`（Web 后台“一键同步素材与列表到从机”）及 `POST /api/v1/cluster/push-media` 定向推片接口。
4. **阶段 4 · PC 浏览器端智能探测与 WebCodecs 硬件切片转码**：
   - `app/src/main/assets/media-slicer.js`：零外部依赖（离线局域网可用），上传前自动探测分辨率与编码；≤ 4K 硬解片源免转码免分割直接分发 + GPU 裁切，超 4K/不兼容片源自动调用浏览器 `VideoEncoder` 硬件加速按各屏拓扑区域（含独立重叠区与旋转）切片封装标准 MP4 并定向推送至各台盒子。
5. **系统级硬件旋转、投屏比例、欢迎词与投影融合 UI 重构**：
   - **原生系统级旋转**：通过平台签名 `IWindowManager` Binder API（`setFixedToUserRotation` + `freezeDisplayRotation` + `persist.sys.app.rotation=original` + `fullUser`）实现真正的系统级 0°/90°/180°/270° 旋转，竖屏满屏 `1080×1920` 零黑边；旋转设置统一纳入 Web 后台「应用设置」按钮并支持主从机联动。
   - **欢迎词横竖屏自适应**：`WelcomeBannerRenderer` 与 Web 编辑器按 `min(W, H)/1080` 与 6% 水平安全边距自动排版，旋转屏幕后自动重绘并保持竖屏预览比例一致。
   - **AirPlay / Miracast 比例适配**：移除强制锁定，统一跟随全局「窗口比例 / 资源比例」设置；修复 GL 窗口模式由裁切（Cover）改为满屏拉伸填充（Stretch-to-Fill）。
   - **投影融合弹窗重构**：左侧全高画布（移除底部冗余文字/按钮）、密集拼接 4 级自适应 LOD（支持至 8×8）、40 步真操作撤销（`Ctrl+Z`）、专业 AV 术语规范化（`Gamma`、`黑电平`、`白平衡/黑位 R/G/B`、`线性/曲面`、`备份/导入`）、单滑条重置图标、点击融合带数值切换 `px/%`、主控开关同步从机；修复测试画面亮度/对比度失效与测试画面下 GL 管线未激活问题；新增素材库 NDI 编辑接口（`GET/PUT /api/v1/ndi/media/{id}`），移除播放列表内欢迎词编辑按钮。
6. **4K UHD 静图解码 + Mali-450 纹理精度与视频帧率专项优化**：
   - `AndroidStillImageDecoder.java` 升级至全 **4K UHD (`3840×2160`)** 精确解码，消除大图二次缩放模糊。
   - 完成 RK3528 Mali-450 A/B/C/D/D+/E/F 全链路真机对照测试，正式上线 **Mode D+（静态图/欢迎词 4 路 FP24 直接采样，阶梯停滞率降至 `0.0%`，0 CPU 开销）** 与 **FP24 直接采样视频管线**（1080p60 = `60.0fps`，4K60 曲面融合 = `58.7fps`）。
   - 新增「**网格密度**」低（`64px`/`30×17`）/中（`40px`/`48×27`，默认）/高（`20px`/`96×54`）3 档可选、未变形直走 2 三角形 `vboQuad`、新增「**边缘抗锯齿**」可选开关（默认关闭 0 帧率损耗且保留四边完整像素，开启后柔化变形外轮廓 `1.25px` 锯齿）。
7. **单主盒网页全流程多机闭环（阶段 1–4 补齐）**：
   - **拼接拓扑持久化 & 全组退出**：主盒持久化 `wall_layout.json`，网页加载自动拉取 `projection/cluster` 恢复多机拓扑与设备列表；「退出拼接」支持全组一键退出并复位裁切框与融合带。
   - **超 4K 切片逻辑节目绑定 & 防二次裁切**：PC 切片推送携带 `sliceGroup` / `origName` / `preSliced=1`，主盒记录 `slice_groups.json`；`clusterSyncAll` 按从机槽位下发对应切片哈希与文件名，播放预切片节目时自动置位 `ProjectionGlView.setSourcePreSliced(true)` 跳过二次 GPU 裁切。
   - **全自动增量同步 + 欢迎词/NDI 同步 + 从机垃圾回收**：`clusterSyncAll` 完整支持 `WELCOME_BANNER` 与 `NDI_STREAM` 同步及重命名同步；上传/重命名/删除/保存列表/欢迎词/NDI/应用播放设置后自动后台增量同步从机，删除素材与手动同步自动触发 TCP `48903` `MEDIA_GC` 清理从机未引用旧素材。
   - **集群实时遥测与全组下发**：TCP `48903` 新增 `HEALTH` 并发查询，投影弹窗顶部设备栏实时展示在线状态、FPS 与剩余存储；新增「同步密度与抗锯齿到全组」与「将当前色彩同步到全组」一键下发按钮。

---

## 7. 用户明确约束与开发红线

接手本项目时请务必遵守以下要求：
1. **10-bit 视频绝不接受软件解码方案**：必须保持硬件解码（`c2.rk.hevc.decoder` + RGA2 等硬件管线）。
2. **DLNA / AirPlay 保持使用 IjkPlayer**：不要退回到 Android 原生 `MediaPlayer`。
3. **投影融合纵横比适配只能动 GPU UV，绝不能动投影网格 (Mesh)**：圆形/异形网格的几何形状必须严格保持不变。
4. **构建必须携带全部 4 个 Gradle 属性**：`-PampDirectHttpsLab=true -PampBootWebLab=true -PampExistingDeveloperDevice=true -PampDedicatedHome=true`。
5. **保持平台签名系统级应用身份**：`app/build.gradle` 中 `debug` 与 `release` 均使用 `signingConfigs.platform`（`app/platform.jks`），可直接调用系统签名级 API，无需退回到 `su` 命令行；安装直接走有线 `adb -s 192.168.1.11:5555 install -r` 覆盖即可。
6. **交互风格**：中文简洁沟通，遇到不确定意图先确认再动手。

---

## 8. 本地测试素材清单

位于 `D:\Unity\Project\AndroidMediaPlayer\test_media\`（在 git worktree 外部，不会污染仓库）：

| 文件名 | 规格说明 |
| --- | --- |
| `test_hevc_10bit_portrait_90.mp4` | 1080p30, HEVC Main 10 (`yuv420p10le`), BT.2020 HLG, `rotate=90` |
| `test_hevc_10bit_60fps.mp4` | 1080p60, HEVC Main 10 (`yuv420p10le`), BT.2020 HLG |
| `test_hevc_10bit_bt709.mp4` | 1080p30, HEVC Main 10 (`yuv420p10le`), BT.709 TV range（用于排查色彩矩阵） |
| `test_hevc_444_8bit.mp4` | 1080p30, HEVC RExt 4:4:4 8-bit (`yuv444p`) |
| `test_hevc_444_10bit.mp4` | 1080p30, HEVC RExt 4:4:4 10-bit (`yuv444p10le`) |
