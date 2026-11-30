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
  src/discover.rs               局域网扫描找手机（IP 变了也能自己连上）
  bundle.py                     打包成 macOS .app（依赖库一起塞进去）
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

### 2.1 华为 / 荣耀必做（不做就是切后台 1 分钟掉线）

实测机型 HUAWEI ELS-AN00（P40 5G，Android 12 / EMUI 12）：**前台服务 + 唤醒锁 + 电池白名单
全都齐了，切后台约 1 分钟仍然被系统 SIGKILL**，日志里留下
`⚠ 上次进程未正常收尾…没有 onDestroy 记录 = 被系统直接杀掉（ROM 清理后台，不是崩溃）`。
这不是代码崩溃，也不是网络问题——是 EMUI 的「应用启动管理」默认按自动策略结束后台应用，
而且**没有任何 API 能改**，只能手动设：

1. 设置 → 电池 → **启动管理** → 找到 lan-mirror → 关掉右侧的**自动管理**
   → 弹窗里「自启动 / 关联启动 / 后台活动」三个开关**全部打开**
   （App 首页的「② 应用启动管理」按钮直接跳到这一页）
2. 打开多任务界面 → 把 lan-mirror 的卡片**下拉锁定**（出现小锁图标）
3. 设置 → 电池 → 更多电池设置 → 「休眠时始终保持网络连接」设为**始终**

**实测结论（2026-11-30，ELS-AN00）：只做第 1 步「关自动管理 + 三个开关全开」，切后台就不再掉线了。**
第 2、3 步是加固项，如果还偶发断，再补上。

装好新版后，如果 App 又被打死，下次打开首页会顶一条**橙色红字**说明「上次是被系统杀掉的
（最后活着 HH:mm:ss）」。这条红字消失 = 设置生效；还在 = 上面三步没设全。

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
| **右上角 × / —** | **关闭 / 最小化（只有无边框窗口才有，带边框时用系统红绿灯）** |
| Cmd+P | 钉住 / 取消（和开关等效） |
| Cmd+B | 有边框 / 无边框 |
| Cmd+I | 换设备（立刻重扫局域网） |
| Cmd+M / Cmd+W | 最小化 / 退出（等价于点 — 和 ×） |
| Cmd + 左键拖动 | 移动窗口（无边框时唯一能挪窗的方式） |

「钉住」= 窗口置顶（macOS 的 `NSFloatingWindowLevel`），压在其他窗口上面，
可以一边看手机画面一边做别的事。窗口位置、尺寸、是否钉住会记在
`~/Library/Application Support/lan-mirror/window.txt`，下次启动原样还原；
万一记成了不想要的状态，用 `--no-pin` / `--no-frameless` 启动一次即可强制关掉。

窗口标题会实时显示分辨率和帧率，对不上 30fps 就说明网络或解码跟不上。

### 3.1 打包成能双击的 .app

```bash
python3 desktop/bundle.py             # 编译 + 打包，产物 dist/Lan Mirror.app
python3 desktop/bundle.py --install   # 顺手覆盖 /Applications 里的那份
```

跑完直接双击 `dist/Lan Mirror.app`，拖进「应用程序」也一样。

浏览器端要填 IP 是因为它跑在网页里；.app 里没有输入框，也**不需要你记 IP**——
连不上就自己扫局域网：

- 双击后先用上次连过的地址；连续 3 秒没画面就开始扫本机所在网段
  （254 个地址、96 线程并发探测，实测 0.7 秒扫完）
- 扫到**一台**就直接切过去，不弹任何框——手机换了 IP、重连了 WiFi 都不用管
- 扫到**多台**才弹列表让你挑；**一台都没扫到**才弹一次手填框（每次启动最多一次，不骚扰）
- 运行中按 **Cmd+I** 立刻重扫；连不上时窗口标题也会提示
- 地址存在 `~/Library/Application Support/lan-mirror/host.txt`，删掉就等于「什么都没记住」

发现走的是「TCP 探 27184 + `/info` 拿设备名」，不是 mDNS：手机端本来就有 `/info`
这个端点，这样**老版本 APK 也能被找到**，不用为了发现功能让所有人重装。

想单独看看手机现在在哪：

```bash
"/Applications/Lan Mirror.app/Contents/MacOS/lan-mirror-desktop" --scan
# 扫描 0.7s，找到 1 台：
#   192.168.2.144 · HUAWEI ELS-AN00 · 720×1600
```

前提是两台机器在同一网段；跨网段（访客 WiFi、AP 隔离）扫不到，会退化成手填。

打包做了三件事，都是为了「换台机器也能跑」：

1. `otool -L` 递归找齐所有非系统动态库（ffmpeg 还牵着 x264/x265/opus/dav1d 一串），
   全部塞进 `Contents/Frameworks`
2. 用 `install_name_tool` 把引用改成 `@executable_path/../Frameworks/…`，
   打包后不再依赖 `/opt/homebrew`
3. 改完 Mach-O 原签名必然失效，Apple Silicon 上不重签会直接被 kill，所以逐个 ad-hoc 重签

两个容易踩的坑：

- **Homebrew 的 `libSDL2-2.0.0.dylib` 是 sdl2-compat，只是个壳**，真正干活的是 SDL3，
  而且是运行期 `dlopen` 找的——`otool` 里看不到这条依赖。漏了它双击就弹
  `Failed loading SDL3 library.`。它按 `@loader_path/libSDL3.dylib` 优先查找，
  所以只要把 SDL3 复制到壳旁边改名 `libSDL3.dylib` 就行，`bundle.py` 已自动处理。
- macOS 15 起首次连接局域网地址会弹「允许查找本地网络设备」，点允许，否则一直连不上。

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

### 后台掉线：一份日志就能定性

手机端「事件日志」里现在有四类关键行。切后台复现一次，看出现的是哪一类：

| 日志 | 含义 | 处置 |
|---|---|---|
| `⚠ 上次进程未正常收尾（最后活着 HH:mm:ss）` | 进程被系统 **SIGKILL**（EMUI 清理后台）。最后活着的时间减掉切后台的时间，就是它撑了多久 | 走「2.1」三步，这是唯一有效的办法 |
| `⚠ 心跳中断 N 秒` | 进程没死，但被**冻结**了，这 N 秒里线程一次都没被调度 | 同上 |
| `屏幕熄灭（投影未停…）` | 屏幕灭了。Android 12 上投影不会停，但 VirtualDisplay 不再出新帧 | 投屏期间别让手机熄屏；服务会在亮熄屏时自动补一次屏幕锁 |
| `视频客户端断开 …：存活 N 秒 / 发出 M 帧` | 链路断了。M 很小 = 一接上就没通；M 几百 = 传着传着断 | 后者多半是网络侧把空闲连接回收了，已加每 2 秒一个 WS ping |
| `体检：客户端 … 累计 … 帧` | 每 30 秒一条常规体检 | 后台期间帧数还在涨 = 编码器正常，问题在网络；不涨 = 采集停了 |

桌面端断流时窗口标题会显示 `无信号（原因）`，并且 6 秒内自动断开重连；
连接和握手都带 3 秒超时，不会像以前那样卡在半开连接上「永远连不上，只能重开客户端」。

## 已知限制

- **Android 14+ 每次连接强制弹录屏授权**，这是系统硬限制，接受它。
- **无障碍注入有 20~50ms 固定延迟**，快速连点会丢，客户端需要做事件合并。
- **华为/荣耀杀后台很狠**：不做「2.1」那三步，切后台约 1 分钟进程就会被 EMUI 直接 SIGKILL
  （前台服务 + 唤醒锁都拦不住，实测 ELS-AN00 / Android 12）。**做「2.1」第 1 步即可解决，实测有效。**
- **编码器优先选硬件**（`OMX.hisi.*` 等）。系统默认在 Kirin 上会挑到 `c2.android.avc.encoder`
  （Codec2 软件编码器），720×1600@60 全走 CPU，发热耗电、也更容易被 ROM 判成高耗电清理。
  硬件不接受该分辨率时会自动回落到软件实现，不会起不来。
- 分辨率或屏幕方向变化时，`MediaCodec` 和 `VirtualDisplay` 必须重建，当前实现会在
  旋转后重新初始化并等下一个 I 帧。
- 未做音频。声音要另开 `AudioRecord` + AAC 通道，协议里已预留 type 但未实现。

## 待办

- [ ] 音频通道
- [ ] 双向剪贴板
- [ ] 码率自适应（按 RTT 和丢帧率调整）
- [ ] 多点触控（`GestureDescription` 支持多 stroke，当前只做单点）
- [ ] macOS 原生客户端（Swift + VideoToolbox，延迟比浏览器低 10~20ms）
