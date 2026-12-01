//! 两条 WebSocket 连接，各自一个线程。
//!
//! 视频线程：读帧 → 解码 → 把最新一帧塞进共享槽位（旧帧直接覆盖，天然不积压）
//! 控制线程：从 channel 收事件 → 写回手机
//!
//! 目标地址放在 `Target` 里，运行期可以整体换掉（窗口里 Cmd+I 换设备）。
//! 每条连接都记着自己建立时的 gen，每轮循环发现 gen 变了就主动退出，
//! 外层循环自然重连到新地址——不需要重启进程。

use std::net::{TcpStream, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicU32, AtomicU64, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};
use tungstenite::{client, Message, WebSocket};

use crate::decode::{DecodedFrame, Decoder};
use crate::protocol;

pub type LatestFrame = Arc<Mutex<Option<DecodedFrame>>>;

/// 一句话状态，主线程拿去显示在窗口标题上。
pub type Status = Arc<Mutex<String>>;

/// 单帧解码耗时（微秒，带平滑）。放进标题里，就能一眼看出
/// 「延迟是客户端解不动，还是手机/网络那边的事」——这个数字很小（个位数 ms），
/// 说明画面慢半拍不是解码造成的，别在客户端瞎折腾。
pub type DecodeCost = Arc<AtomicU32>;

/// 链路体检。
///
/// 只靠「当前 fps」看不出卡在哪一段：网络断流、丢帧后等 IDR、编码器停了，
/// 三种情况在标题上都只是「帧率变低」。这里把两类事件分开计数：
///
/// - `stalls`：**帧流断了**（连续出帧中突然 300ms 没有新帧）→ 网络或手机不再产帧
/// - `starves`：**帧还在到、但解不出画面**（丢帧破坏了参考链，在等下一个 IDR）
///
/// 两者都小、帧率却上不去，才轮到怀疑编码器或 CPU。
#[derive(Default)]
pub struct LinkStats {
    pub stalls: AtomicU32,
    pub max_gap_ms: AtomicU32,
    pub starves: AtomicU32,
}

impl LinkStats {
    fn reset(&self) {
        self.stalls.store(0, Ordering::Relaxed);
        self.max_gap_ms.store(0, Ordering::Relaxed);
        self.starves.store(0, Ordering::Relaxed);
    }

    /// (断流次数, 最长断流毫秒, 等 IDR 次数)
    pub fn snapshot(&self) -> (u32, u32, u32) {
        (
            self.stalls.load(Ordering::Relaxed),
            self.max_gap_ms.load(Ordering::Relaxed),
            self.starves.load(Ordering::Relaxed),
        )
    }
}

/// 手机端端口（视频和控制都挂在 27184 上，用路径区分）
const PORT: u16 = 27184;

/// 建立 TCP 连接的上限
const CONNECT_TIMEOUT: Duration = Duration::from_secs(3);

/// 握手（发 GET、等 101）的上限。被冻结的手机会接受连接但永不回应
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(3);

/// 视频连接多久没收到任何字节就判定失效。
/// 手机端每 2 秒发一个 WS ping，正常情况下不会超过 2 秒；给到 6 秒是留余量。
const STALL: Duration = Duration::from_secs(6);

fn set_status(status: &Status, text: impl Into<String>) {
    if let Ok(mut s) = status.lock() {
        *s = text.into();
    }
}

/// 当前要连的手机。gen 每次换地址自增，线程据此判断「我这条连接过期了」。
pub struct Target {
    host: Mutex<String>,
    gen: AtomicU64,
    /// 视频链路一断就自增，逼控制线程也重连
    kick: AtomicU64,
}

impl Target {
    pub fn new(host: impl Into<String>) -> Arc<Self> {
        Arc::new(Self {
            host: Mutex::new(host.into()),
            gen: AtomicU64::new(0),
            kick: AtomicU64::new(0),
        })
    }

    /// (地址, 当前代号)
    pub fn current(&self) -> (String, u64) {
        let host = self.host.lock().map(|s| s.clone()).unwrap_or_default();
        (host, self.gen.load(Ordering::Relaxed))
    }

    pub fn generation(&self) -> u64 {
        self.gen.load(Ordering::Relaxed)
    }

    /// 换地址，返回 false 表示地址没变、不用重连
    pub fn set(&self, host: String) -> bool {
        let Ok(mut cur) = self.host.lock() else {
            return false;
        };
        if *cur == host {
            return false;
        }
        *cur = host;
        self.gen.fetch_add(1, Ordering::Relaxed);
        true
    }

    fn kicked(&self) -> u64 {
        self.kick.load(Ordering::Relaxed)
    }

    /// 视频断了就踢一下控制线程。
    ///
    /// 两条连接是各自独立的 TCP：手机 Wi-Fi 抖一下，视频那条先报错，
    /// 控制那条往往还「看起来是通的」（send 成功其实只是写进内核缓冲区），
    /// 于是能看画面却点不动手机。踢一下让它跟着重连，代价只有几十毫秒。
    fn kick(&self) {
        self.kick.fetch_add(1, Ordering::Relaxed);
    }
}

pub fn video_url(host: &str) -> String {
    format!("ws://{host}:{PORT}/video")
}

pub fn control_url(host: &str) -> String {
    format!("ws://{host}:{PORT}/control")
}

/// 连上去并完成 WebSocket 握手，两个阶段都有超时。
///
/// 不能直接用 `tungstenite::connect(url)`：它内部是 `TcpStream::connect` 加一次
/// **没有超时**的握手读。手机被系统冻结时，内核还会替它完成 TCP 三次握手
/// （syn/ack 是内核回的，进程没被调度也照样建连），于是客户端卡在等 101 响应上
/// 永远不返回——窗口停在最后一帧、线程不再重试，从外面看就是「彻底连不上，
/// 必须重开客户端」。加上超时之后，失败变成每 0.7 秒重试一次，手机一解冻就自动回来。
fn open_ws(url: &str, host: &str, read_timeout: Duration) -> Result<WebSocket<TcpStream>> {
    let addrs: Vec<_> = (host, PORT)
        .to_socket_addrs()
        .map_err(|e| anyhow!("解析 {host}:{PORT} 失败: {e}"))?
        .collect();
    if addrs.is_empty() {
        return Err(anyhow!("{host}:{PORT} 解析不出地址"));
    }

    let mut tcp = None;
    let mut last: Option<anyhow::Error> = None;
    for addr in &addrs {
        match TcpStream::connect_timeout(addr, CONNECT_TIMEOUT) {
            Ok(s) => {
                tcp = Some(s);
                break;
            }
            // 两种失败原因对用户完全是两件事，别都糊成「连不上」：
            // 拒绝连接 = 端口上没人听 = 服务被系统杀了（EMUI 清理后台的典型结果）；
            // 超时 = 手机还活着但没响应 = 被冻结、休眠或在别的网段。
            Err(e) => {
                last = Some(match e.kind() {
                    std::io::ErrorKind::ConnectionRefused => anyhow!(
                        "手机端服务不在了（端口拒绝连接，多半是被系统杀掉的），去手机上重新「开始投屏」"
                    ),
                    std::io::ErrorKind::TimedOut => {
                        anyhow!("连不上手机（超时：可能被冻结、休眠，或不在同一网络）")
                    }
                    _ => anyhow!("连不上手机 {addr}：{e}"),
                })
            }
        }
    }
    let tcp = tcp.ok_or_else(|| last.unwrap_or_else(|| anyhow!("没有可用地址")))?;

    tcp.set_nodelay(true).ok();
    tcp.set_read_timeout(Some(HANDSHAKE_TIMEOUT))?;
    let (ws, _resp) = client(url, tcp).map_err(|e| anyhow!("握手失败: {e}"))?;
    ws.get_ref().set_read_timeout(Some(read_timeout))?;
    Ok(ws)
}

/// 视频线程：连上 → 收流解码 → 断了就重连，直到窗口关闭。
///
/// 之前这里是一次性的：手机端服务被系统杀掉（华为尤其常见）时连接断开，
/// 整个进程跟着静默退出，看起来就像客户端自己崩了。改成重连后，
/// 手机端点一下「开始投屏」，窗口一秒内自己接上，不用重开客户端。
pub fn spawn_video(
    target: Arc<Target>,
    latest: LatestFrame,
    stop: Arc<AtomicBool>,
    status: Status,
    cost: DecodeCost,
    link: Arc<LinkStats>,
    ctrl: Sender<Vec<u8>>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut last_msg = String::new();
        while !stop.load(Ordering::Relaxed) {
            let (host, gen) = target.current();
            // 还没定地址（正在扫局域网）：别拿空地址去连，也别刷错误
            if host.is_empty() {
                set_status(&status, "正在搜索局域网内的手机…");
                thread::sleep(Duration::from_millis(300));
                continue;
            }
            if let Err(e) = video_session(
                &host, gen, &target, &latest, &stop, &status, &cost, &link, &ctrl,
            ) {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                let msg = format!("{e:#}");
                // 视频这条断了，控制那条多半也已经废了（send 只是写进内核缓冲区，
                // 不会报错），不一起重连就会出现「能看画面却点不动」
                target.kick();
                // 手机没起服务时会每秒重试一次，同样的错误只打一遍日志
                if msg != last_msg {
                    eprintln!("视频: {msg}");
                    last_msg = msg.clone();
                }
                set_status(&status, msg);
            }

            if stop.load(Ordering::Relaxed) {
                break;
            }
            // 丢掉旧画面，免得重连后还停在上一帧，看不出是断的
            if let Ok(mut slot) = latest.lock() {
                *slot = None;
            }
            set_status(&status, "重连中…");
            thread::sleep(Duration::from_millis(700));
        }
    })
}

fn video_session(
    host: &str,
    gen: u64,
    target: &Target,
    latest: &LatestFrame,
    stop: &Arc<AtomicBool>,
    status: &Status,
    cost: &DecodeCost,
    link: &LinkStats,
    ctrl: &Sender<Vec<u8>>,
) -> Result<()> {
    let url = video_url(host);
    // 连接和握手都带超时；收发阶段用 300ms 读超时，好让 stop 标志及时生效。
    // open_ws 的报错已经自带「为什么连不上」，这里不再套一层前缀，免得标题过长。
    let mut ws = open_ws(&url, host, Duration::from_millis(300))?;

    let mut decoder = Decoder::new()?;
    let mut decoded = Vec::with_capacity(4);
    let mut buf: Vec<u8> = Vec::with_capacity(256 * 1024);
    let mut announced = false;
    let mut last_rx = Instant::now();

    // ---- 卡顿归因用的状态 ----
    link.reset();
    let mut last_frame_at = Instant::now();
    // 连续快速出帧的计数：静止画面本来就不出帧，不能算「断流」。
    // 只有「刚才还在连续出帧」时出现的空档才是真的卡。
    let mut fast_streak = 0u32;
    let mut last_output_at = Instant::now();
    let mut seen_output = false;
    let mut starving = false;
    let mut last_idr_req =
        Instant::now().checked_sub(Duration::from_secs(2)).unwrap_or_else(Instant::now);

    set_status(status, "已连接，等待画面…");

    while !stop.load(Ordering::Relaxed) {
        // 换设备了：主动断开，让外层循环去连新地址。
        // 读超时 300ms，所以最迟 0.3 秒就会走到这里。
        if target.generation() != gen {
            return Ok(());
        }

        // 手机端每 2 秒发一个 ping（静止画面时也一样），6 秒一个字节都没有
        // 说明这条链路已经死了：可能是 Wi-Fi 掉了，也可能是进程被系统冻结。
        // 主动断开重连，比卡在旧 socket 上干等强得多——重连成功会立刻要一帧 IDR。
        if last_rx.elapsed() > STALL {
            return Err(anyhow!(
                "{} 秒没收到数据，已断开重连（手机端可能被系统冻结或网络断了）",
                last_rx.elapsed().as_secs()
            ));
        }

        match ws.read() {
            Ok(Message::Binary(data)) => {
                last_rx = Instant::now();
                // 帧间隔：只在「刚才还在连续出帧」时判定断流。静止画面本来就不产帧，
                // 把它算成卡顿会让计数毫无意义。
                let gap = last_rx.saturating_duration_since(last_frame_at);
                if fast_streak >= 5
                    && gap >= Duration::from_millis(300)
                    && gap <= Duration::from_secs(3)
                {
                    link.stalls.fetch_add(1, Ordering::Relaxed);
                    link.max_gap_ms
                        .fetch_max(gap.as_millis() as u32, Ordering::Relaxed);
                }
                fast_streak = if gap < Duration::from_millis(80) {
                    fast_streak.saturating_add(1)
                } else {
                    1
                };
                last_frame_at = last_rx;

                buf.clear();
                buf.extend_from_slice(&data);

                let Some(frame) = protocol::parse_frame(&buf) else {
                    continue;
                };

                decoded.clear();
                let t0 = Instant::now();
                let pushed = decoder.push(frame.flag, frame.payload, &mut decoded);
                // 单帧抖动没意义，看趋势：7/8 旧值 + 1/8 新值
                let us = t0.elapsed().as_micros().min(9_999) as u32;
                let prev = cost.load(Ordering::Relaxed);
                let next = if prev == 0 {
                    us
                } else {
                    ((prev as u64 * 7 + us as u64) / 8) as u32
                };
                cost.store(next, Ordering::Relaxed);
                if let Err(e) = pushed {
                    eprintln!("解码: {e}");
                    continue;
                }

                if !announced && decoder.has_config() {
                    announced = true;
                    set_status(status, "已收到 SPS/PPS");
                }

                // 一次 push 可能出多帧，只保留最后一张，中间的直接丢
                if let Some(last) = decoded.pop() {
                    last_output_at = Instant::now();
                    seen_output = true;
                    starving = false;
                    if let Ok(mut slot) = latest.lock() {
                        *slot = Some(last);
                    }
                } else if seen_output
                    && !starving
                    && last_output_at.elapsed() >= Duration::from_millis(250)
                {
                    // 帧一直在到、却 250ms 解不出画面：参考链断了，在等下一个 IDR。
                    // 手机端每秒才出一个 I 帧，干等最坏就是整整一秒的静止画面。
                    // 主动要一帧，把恢复时间压到两三帧。
                    starving = true;
                    link.starves.fetch_add(1, Ordering::Relaxed);
                    if last_idr_req.elapsed() >= Duration::from_millis(400) {
                        last_idr_req = Instant::now();
                        let _ = ctrl.send(protocol::idr_event());
                    }
                }
            }
            Ok(Message::Close(_)) => return Ok(()),
            // Ping / Pong / Text：链路上有字节就说明还活着
            Ok(_) => last_rx = Instant::now(),
            Err(tungstenite::Error::Io(e))
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::WouldBlock | std::io::ErrorKind::TimedOut
                ) =>
            {
                continue;
            }
            Err(e) => return Err(anyhow!("{e}")),
        }
    }

    Ok(())
}

pub fn spawn_control(
    target: Arc<Target>,
    rx: Receiver<Vec<u8>>,
    stop: Arc<AtomicBool>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut warned = false;
        while !stop.load(Ordering::Relaxed) {
            let (host, gen) = target.current();
            if host.is_empty() {
                thread::sleep(Duration::from_millis(300));
                continue;
            }
            match control_session(&host, gen, &target, &rx, &stop) {
                Ok(()) => {
                    // 正常收尾只有三种：窗口关了、换了设备、视频断了要一起重连。
                    // 前两种已经在上面处理过，这里统一「不退出、重连一次」。
                    // （旧实现在这里 break，换设备后控制线程就彻底死了，只能看不能点）
                    if stop.load(Ordering::Relaxed) {
                        break;
                    }
                    thread::sleep(Duration::from_millis(200));
                }
                Err(e) => {
                    if stop.load(Ordering::Relaxed) {
                        break;
                    }
                    if !warned {
                        eprintln!("控制: {e:#}（稍后自动重试）");
                        warned = true;
                    }
                    thread::sleep(Duration::from_millis(700));
                }
            }
        }
    })
}

fn control_session(
    host: &str,
    gen: u64,
    target: &Target,
    rx: &Receiver<Vec<u8>>,
    stop: &Arc<AtomicBool>,
) -> Result<()> {
    let url = control_url(host);
    let mut ws = open_ws(&url, host, Duration::from_millis(100))
        .map_err(|e| anyhow!("连不上 {url}: {e}"))?;

    let kick0 = target.kicked();
    let mut last_probe = Instant::now();

    while !stop.load(Ordering::Relaxed) {
        if target.generation() != gen {
            return Ok(());
        }
        // 视频那条断了说明网络抖过，这条也得重建，否则会「能看不能点」
        if target.kicked() != kick0 {
            return Ok(());
        }
        match rx.recv_timeout(Duration::from_millis(100)) {
            Ok(bytes) => {
                ws.send(Message::binary(bytes))
                    .map_err(|e| anyhow!("发送失败: {e}"))?;
                last_probe = Instant::now();
            }
            Err(RecvTimeoutError::Timeout) => {}
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }

        // 空闲时每 2 秒做一次读探测。只靠 send 是发现不了断线的：
        // 对端被冻结或换了网络时，数据只是写进内核缓冲区，永远不报错，
        // 表现就是「画面正常但点手机没反应」。
        if last_probe.elapsed() >= Duration::from_secs(2) {
            last_probe = Instant::now();
            match ws.read() {
                Ok(_) => {}
                Err(tungstenite::Error::Io(e))
                    if matches!(
                        e.kind(),
                        std::io::ErrorKind::WouldBlock
                            | std::io::ErrorKind::TimedOut
                            | std::io::ErrorKind::Interrupted
                    ) => {}
                Err(tungstenite::Error::ConnectionClosed) => {
                    return Err(anyhow!("连接已被手机端关闭"))
                }
                Err(e) => return Err(anyhow!("{e}")),
            }
        }
    }

    Ok(())
}
