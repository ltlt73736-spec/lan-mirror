//! 两条 WebSocket 连接，各自一个线程。
//!
//! 视频线程：读帧 → 解码 → 把最新一帧塞进共享槽位（旧帧直接覆盖，天然不积压）
//! 控制线程：从 channel 收事件 → 写回手机

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc::{Receiver, RecvTimeoutError};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

use anyhow::{anyhow, Result};
use tungstenite::{connect, Message};

use crate::decode::{DecodedFrame, Decoder};
use crate::protocol;

pub type LatestFrame = Arc<Mutex<Option<DecodedFrame>>>;

/// 一句话状态，主线程拿去显示在窗口标题上。
pub type Status = Arc<Mutex<String>>;

fn set_status(status: &Status, text: impl Into<String>) {
    if let Ok(mut s) = status.lock() {
        *s = text.into();
    }
}

pub fn video_url(host: &str) -> String {
    format!("ws://{host}:27184/video")
}

pub fn control_url(host: &str) -> String {
    format!("ws://{host}:27184/control")
}

/// 视频线程：连上 → 收流解码 → 断了就重连，直到窗口关闭。
///
/// 之前这里是一次性的：手机端服务被系统杀掉（华为尤其常见）时连接断开，
/// 整个进程跟着静默退出，看起来就像客户端自己崩了。改成重连后，
/// 手机端点一下「开始投屏」，窗口一秒内自己接上，不用重开客户端。
pub fn spawn_video(
    host: String,
    latest: LatestFrame,
    stop: Arc<AtomicBool>,
    status: Status,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut last_msg = String::new();
        while !stop.load(Ordering::Relaxed) {
            if let Err(e) = video_session(&host, &latest, &stop, &status) {
                if stop.load(Ordering::Relaxed) {
                    break;
                }
                let msg = format!("{e:#}");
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
    latest: &LatestFrame,
    stop: &Arc<AtomicBool>,
    status: &Status,
) -> Result<()> {
    let url = video_url(host);
    let (mut ws, _) = connect(url.as_str()).map_err(|e| anyhow!("连不上 {url}: {e}"))?;

    // 读超时是为了让 stop 标志能及时生效，否则关窗口后线程还挂在 read 上
    if let tungstenite::stream::MaybeTlsStream::Plain(tcp) = ws.get_ref() {
        let _ = tcp.set_read_timeout(Some(Duration::from_millis(300)));
    }

    let mut decoder = Decoder::new()?;
    let mut decoded = Vec::with_capacity(4);
    let mut buf: Vec<u8> = Vec::with_capacity(256 * 1024);
    let mut announced = false;

    set_status(status, "已连接，等待画面…");

    while !stop.load(Ordering::Relaxed) {
        match ws.read() {
            Ok(Message::Binary(data)) => {
                buf.clear();
                buf.extend_from_slice(&data);

                let Some(frame) = protocol::parse_frame(&buf) else {
                    continue;
                };

                decoded.clear();
                if let Err(e) = decoder.push(frame.flag, frame.payload, &mut decoded) {
                    eprintln!("解码: {e}");
                    continue;
                }

                if !announced && decoder.has_config() {
                    announced = true;
                    set_status(status, "已收到 SPS/PPS");
                }

                // 一次 push 可能出多帧，只保留最后一张，中间的直接丢
                if let Some(last) = decoded.pop() {
                    if let Ok(mut slot) = latest.lock() {
                        *slot = Some(last);
                    }
                }
            }
            Ok(Message::Close(_)) => return Ok(()),
            Ok(_) => {}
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
    host: String,
    rx: Receiver<Vec<u8>>,
    stop: Arc<AtomicBool>,
) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        let mut warned = false;
        while !stop.load(Ordering::Relaxed) {
            match control_session(&host, &rx, &stop) {
                Ok(()) => break,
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

fn control_session(host: &str, rx: &Receiver<Vec<u8>>, stop: &Arc<AtomicBool>) -> Result<()> {
    let url = control_url(host);
    let (mut ws, _) = connect(url.as_str()).map_err(|e| anyhow!("连不上 {url}: {e}"))?;

    while !stop.load(Ordering::Relaxed) {
        match rx.recv_timeout(Duration::from_millis(100)) {
            Ok(bytes) => {
                ws.send(Message::binary(bytes))
                    .map_err(|e| anyhow!("发送失败: {e}"))?;
            }
            Err(RecvTimeoutError::Timeout) => continue,
            Err(RecvTimeoutError::Disconnected) => return Ok(()),
        }
    }

    Ok(())
}
