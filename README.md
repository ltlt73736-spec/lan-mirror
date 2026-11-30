# lan-mirror

局域网端到端的安卓投屏 + 反向控制。不依赖 adb、不依赖 root、不需要 USB 线。

手机端是一个自建 App（MediaProjection 采集 + MediaCodec 硬编），Mac 端是一个浏览器页面
（WebCodecs 解码 + Canvas 渲染），中间只有一条局域网 WebSocket。

## 为什么不用 scrcpy

scrcpy 靠 adb 把 `scrcpy-server.jar` 推到手机、以 **shell 用户（uid 2000）** 身份运行，
拿到 `INJECT_EVENTS` 权限来注入触摸。这个权限是 `signature|privileged|shell` 级别的，
普通 App 无论怎么写都拿不到——所以「scrcpy 套个 App 壳」这条路在技术上就是封死的。

本项目的取舍：

| 能力 | scrcpy | lan-mirror |
|---|---|---|
| 屏幕采集 | SurfaceControl（shell 权限） | MediaProjection（用户授权，Android 14 起每次弹框） |
| 输入注入 | InputManager.injectInputEvent | AccessibilityService.dispatchGesture |
| 传输 | adb tunnel | 局域网 WebSocket 直连 |
| 前提条件 | USB 调试 / 无线调试配对 | 装 APK + 开无障碍 |
| 延迟 | 更低（少了无障碍那一层） | 多 20~50ms |

**能抄的部分抄了**：MediaCodec 的编码参数、SPS/PPS 处理、控制消息的二进制紧凑编码。
**不能抄的部分换了实现**：注入走无障碍。

## 目录

```
android/            手机端 App（Kotlin，单 module，零第三方依赖）
  app/src/main/kotlin/com/sleepeveryday/lanmirror/
    MainActivity.kt              权限申请、服务启停、显示连接地址
    MirrorService.kt             前台服务，串起 采集 → 编码 → 服务端
    capture/ScreenCapturer.kt    MediaProjection + VirtualDisplay
    encode/H264Encoder.kt        MediaCodec Surface 模式硬编
    net/Protocol.kt              帧封装、Annex-B → AVCC 转换、控制消息编解码
    net/WebSocketServer.kt       最小 RFC6455 实现（不引依赖）
    input/RemoteInputService.kt  AccessibilityService，手势注入
desktop/            PC 端客户端（Rust + SDL2 + FFmpeg）
  src/main.rs                   窗口、事件循环、渲染、鼠标键盘映射
  src/net.rs                    两条 WebSocket 连接线程
  src/decode.rs                 FFmpeg 软解，输出 YUV420P
  src/protocol.rs               帧解析、AVCC → Annex-B、控制事件编码
web/                备用客户端（原生 JS + WebCodecs，零构建，适合临时用/无法编译 Rust 时）
docs/protocol.md    传输协议定义
```

## 传输结构

两个端口，四个端点：

```
27183  TCP     裸 H.264 流，可直接喂 ffplay 验证
27184  WS      /video    服务端 → 客户端，H.264 帧
               /control  客户端 → 服务端，控制事件
               /info     握手，返回设备名与分辨率
```

视频和控制走**两条独立连接**，避免一个大 I 帧把点击事件堵在 TCP 缓冲区里。

## 跑起来

### 1. 构建 APK

已在本机验证通过（AGP 8.13.2 + Kotlin 2.2.20 + Gradle 8.14，产物 874KB）：

```bash
cd android
./gradlew :app:assembleDebug
# 产物：android/app/build/outputs/apk/debug/app-debug.apk
```

要求：JDK 17、Android SDK（`local.properties` 里写 `sdk.dir`，compileSdk 35 / build-tools 36）。

两个环境上的坑：

- Gradle 会删除上次构建的 class 文件，本机沙箱禁止在项目目录内 `unlink`，需要放开沙箱执行，
  否则报 `Unable to delete directory .../kotlin-classes/debug`。它不是代码错误。
- 若仍报同一句，`./gradlew --stop && pkill -f KotlinCompileDaemon`，再把 `app/build`
  改名成别的名字（不是删除），然后 `-Pkotlin.incremental=false` 重编。

`sourceSets["main"].java.srcDirs("src/main/kotlin")` 是必须的——Kotlin 源码放在 `kotlin/` 目录时
AGP 不会自动识别，删掉这行会编译出「找不到类」。

### 2. 装到手机并授权

1. 安装 APK，打开 App
2. 点「开始投屏」→ 系统弹出录屏授权 → 允许（Android 14 起每次连接都要点一次，无法绕过）
3. 点「开启控制」→ 跳到无障碍设置 → 找到 lan-mirror → 打开
   - 如果提示「受限设置」，去「设置 → 应用 → lan-mirror → 允许受限设置」放行
4. App 首页会显示 `192.168.x.x:27184`

### 3. 编译运行 PC 端（Rust）

本机已装 ffmpeg 8 和 SDL2，只差 `pkg-config`（cargo 靠它定位这两个库）：

```bash
brew install pkg-config
cd desktop
cargo run --release -- 192.168.x.x
```

想把窗口当成钉在桌面上的小窗用：

```bash
./target/release/lan-mirror-desktop 192.168.2.144 --pin --frameless
```

首次编译约 2～4 分钟，`desktop/target` 会占 600～800MB。

操作方式：

| 操作 | 效果 |
|---|---|
| 左键点击 / 按住拖动 | 点按 / 滑动（松开时按移动距离自动判定） |
| 右键 | 返回 |
| 中键 | 回桌面 |
| 滚轮 | 上下滑动 |
| Esc | 返回 |
| Ctrl+Tab | 最近任务 |
| Ctrl+Q / Cmd+Q | 退出（不能用 Esc 退，它被占成返回键了） |
| **右上角开关** | **钉住 / 取消钉住，蓝色为已钉住** |
| Cmd+P | 钉住 / 取消（和开关等效） |
| Cmd+B | 有边框 / 无边框 |
| Cmd + 左键拖动 | 移动窗口（无边框时唯一能挪窗的方式） |

「钉住」= 窗口置顶（macOS 的 `NSFloatingWindowLevel`），压在其他窗口上面，
可以一边看手机画面一边做别的事。窗口位置、尺寸、是否钉住会记在
`~/Library/Application Support/lan-mirror/window.txt`，下次启动原样还原；
万一记成了不想要的状态，用 `--no-pin` / `--no-frameless` 启动一次即可强制关掉。

窗口标题会实时显示分辨率和帧率，对不上 30fps 就说明网络或解码跟不上。

### 4. 备用：浏览器客户端

Rust 编译不方便时（比如在别的机器上），`web/` 也能用：

```bash
cd web && ./serve.command     # 或 python3 -m http.server 8080
```

打开 http://localhost:8080 ，填手机 IP。必须是 `localhost`，WebCodecs 只在安全上下文可用。

> 两个客户端走的是同一套协议，可以互换，也可以同时连（服务端是多播的）。

### 调试：先确认视频链路

不管用哪个客户端，怀疑问题时先用 ffplay 验证手机端有没有在正常推流：

```bash
ffplay -fflags nobuffer -flags low_delay -framedrop tcp://192.168.x.x:27183
```

出画面 = 采集和编码没问题，问题在客户端；不出画面 = 手机端没起来或端口被拦。

## 已知限制

- **Android 14+ 每次连接强制弹录屏授权**，这是系统硬限制，接受它。
- **无障碍注入有 20~50ms 固定延迟**，快速连点会丢，客户端需要做事件合并。
- **华为/荣耀杀后台很狠**，必须允许后台运行 + 关闭电池优化，否则息屏几分钟连接就断。
- 分辨率或屏幕方向变化时，`MediaCodec` 和 `VirtualDisplay` 必须重建，当前实现会在
  旋转后重新初始化并等下一个 I 帧。
- 未做音频。声音要另开 `AudioRecord` + AAC 通道，协议里已预留 type 但未实现。

## 待办

- [ ] 音频通道
- [ ] 双向剪贴板
- [ ] 码率自适应（按 RTT 和丢帧率调整）
- [ ] 多点触控（`GestureDescription` 支持多 stroke，当前只做单点）
- [ ] macOS 原生客户端（Swift + VideoToolbox，延迟比浏览器低 10~20ms）
