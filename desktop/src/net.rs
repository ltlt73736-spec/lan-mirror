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

pub fn video_url(host: &str) -> String {
    format!("ws://{host}:27184/video")
}

pub fn control_url(host: &str) -> String {
    format!("ws://{host}:27184/control")
}

pub fn spawn_video(host: String, latest: LatestFrame, stop: Arc<AtomicBool>) -> thread::JoinHandle<()> {
    thread::spawn(move || {
        if let Err(e) = video_loop(&host, &latest, &stop) {
            if !stop.load(Ordering::Relaxed) {
                eprintln!("视频中断: {e:#}");
            }
        }
        stop.store(true, Ordering::Relaxed);
    })
}

fn video_loop(host: &str, latest: &LatestFrame, stop: &Arc<AtomicBool>) -> Result<()> {
    let url = video_url(host);
    let (mut ws, _) = connect(url.as_str()).map_err(|e| anyhow!("连不上 {url}: {e}"))?;

    // 读超时是为了让 stop 标志能及时生效，否则关窗口后线程还挂在 read 上
    if let tungstenite::stream::MaybeTlsStream::Plain(tcp) = ws.get_ref() {
        let _ = tcp.set_read_timeout(Some(Duration::from_millis(300)));
    }

    let mut decoder = Decoder::new()?;
    let mut decoded = Vec::with_capacity(4);
    let mut buf: Vec<u8> = Vec::with_capacity(256 * 1024);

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

                // 一次 push 可能出多帧，只保留最后一张，中间的直接丢
                if let Some(last) = decoded.pop() {
                    if let Ok(mut slot) = latest.lock() {
                        *slot = Some(last);
                    }
                }
            }
            Ok(Message::Close(_)) => break,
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
        if let Err(e) = control_loop(&host, &rx, &stop) {
            if !stop.load(Ordering::Relaxed) {
                eprintln!("控制中断: {e:#}");
            }
        }
    })
}

fn control_loop(host: &str, rx: &Receiver<Vec<u8>>, stop: &Arc<AtomicBool>) -> Result<()> {
    let url = control_url(host);
    let (mut ws, _) = connect(url.as_str()).map_err(|e| anyhow!("连不上 {url}: {e}"))?;

    while !stop.load(Ordering::Relaxed) {
        match rx.recv_timeout(Duration::from_millis(100)) {
            Ok(bytes) => {
                ws.send(Message::binary(bytes))
                    .map_err(|e| anyhow!("发送失败: {e}"))?;
            }
            Err(RecvTimeoutError::Timeout) => continue,
            Err(RecvTimeoutError::Disconnected) => break,
        }
    }

    Ok(())
}
