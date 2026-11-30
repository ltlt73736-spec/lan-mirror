//! 局域网发现：扫一遍本机所在网段，找出开着 27184 的机器，再用 `/info` 拿设备名。
//!
//! 存在的意义是「手机 IP 变了也能自己连上」：换 WiFi、路由器重新分配地址之后，
//! 用户不需要知道新 IP，也不需要改手机端——`/info` 这个端点本来就有。
//!
//! 不用 mDNS 的原因：手机端没做服务注册，加一套 NsdManager 意味着所有人都要重装 APK；
//! 而 TCP 直连探测对现有版本就有效。254 个地址、96 个线程、220ms 超时，实测 1 秒内扫完。

use std::net::{Ipv4Addr, SocketAddr, TcpStream, UdpSocket};
use std::process::Command;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Mutex;
use std::thread;
use std::time::Duration;

use tungstenite::{client, Message};

pub const PORT: u16 = 27184;

/// 单次扫描最多探多少个地址（多网卡时防止把整个 /16 打一遍）
const MAX_HOSTS: usize = 900;
const PROBE_TIMEOUT: Duration = Duration::from_millis(220);
const WORKERS: usize = 96;

#[derive(Clone, Debug)]
pub struct Device {
    pub ip: String,
    pub name: String,
    pub w: u32,
    pub h: u32,
}

impl Device {
    /// 弹框里显示的一行：`192.168.1.23 · Xiaomi 14`
    pub fn label(&self) -> String {
        if self.name.is_empty() {
            self.ip.clone()
        } else if self.w > 0 {
            format!("{} · {} · {}×{}", self.ip, self.name, self.w, self.h)
        } else {
            format!("{} · {}", self.ip, self.name)
        }
    }
}

/// 扫一遍局域网。`seed` 是上次连过的地址，只用来决定先扫哪个网段。
pub fn scan(seed: &str) -> Vec<Device> {
    let own = own_ip();
    let seed_ip: Option<Ipv4Addr> = seed.trim().parse().ok();

    let mut hosts: Vec<Ipv4Addr> = Vec::new();
    for (net, prefix) in subnets() {
        for ip in hosts_of(net, prefix) {
            if Some(ip) == own {
                continue;
            }
            if !hosts.contains(&ip) {
                hosts.push(ip);
            }
            if hosts.len() >= MAX_HOSTS {
                break;
            }
        }
        if hosts.len() >= MAX_HOSTS {
            break;
        }
    }
    if hosts.is_empty() {
        return Vec::new();
    }
    // 上次那台所在的 /24 排前面，通常第一个就命中
    if let Some(s) = seed_ip {
        hosts.sort_by_key(|ip| if same_24(*ip, s) { 0 } else { 1 });
    }

    let open: Mutex<Vec<(Ipv4Addr, TcpStream)>> = Mutex::new(Vec::new());
    let cursor = AtomicUsize::new(0);
    let workers = WORKERS.min(hosts.len());

    thread::scope(|s| {
        for _ in 0..workers {
            s.spawn(|| loop {
                let i = cursor.fetch_add(1, Ordering::Relaxed);
                let Some(ip) = hosts.get(i).copied() else {
                    break;
                };
                let addr = SocketAddr::from((ip, PORT));
                if let Ok(stream) = TcpStream::connect_timeout(&addr, PROBE_TIMEOUT) {
                    if let Ok(mut g) = open.lock() {
                        // 端口开着就够了；连接留着给 /info 复用，省一次握手
                        g.push((ip, stream));
                    }
                }
            });
        }
    });

    let Ok(mut open) = open.into_inner() else {
        return Vec::new();
    };
    let mut devices: Vec<Device> = open.drain(..).map(|(ip, s)| probe(ip, s)).collect();
    devices.sort_by_key(|d| {
        d.ip.parse::<Ipv4Addr>()
            .map(u32::from)
            .unwrap_or(u32::MAX)
    });
    devices
}

/// 用已经建好的 TCP 连接问一次 `/info`，拿设备名和分辨率；失败也不影响这台被列出来。
fn probe(ip: Ipv4Addr, stream: TcpStream) -> Device {
    let mut dev = Device {
        ip: ip.to_string(),
        name: String::new(),
        w: 0,
        h: 0,
    };
    let _ = stream.set_read_timeout(Some(Duration::from_millis(700)));
    let _ = stream.set_write_timeout(Some(Duration::from_millis(700)));

    let Ok((mut ws, _)) = client(format!("ws://{ip}:{PORT}/info"), stream) else {
        return dev;
    };
    // 服务端推一条文本帧就关；中间可能夹着 ping
    for _ in 0..3 {
        match ws.read() {
            Ok(Message::Text(text)) => {
                let text = text.as_str();
                dev.name = json_str(text, "device").unwrap_or_default();
                dev.w = json_num(text, "width").unwrap_or(0);
                dev.h = json_num(text, "height").unwrap_or(0);
                break;
            }
            Ok(_) => continue,
            Err(_) => break,
        }
    }
    dev
}

// ---------------------------------------------------------------- 本机网段

/// 本机所在的网段列表。只取 `en*`（Wi-Fi / 有线 / iPhone 共享），
/// 不碰 utun 这类 VPN 地址，否则白扫一遍还可能很慢。
fn subnets() -> Vec<(Ipv4Addr, u8)> {
    let mut out: Vec<(Ipv4Addr, u8)> = Vec::new();
    if let Ok(output) = Command::new("/sbin/ifconfig").output() {
        let text = String::from_utf8_lossy(&output.stdout);
        let mut iface = String::new();
        for line in text.lines() {
            if !line.starts_with([' ', '\t']) {
                iface = line.split(':').next().unwrap_or("").to_string();
                continue;
            }
            let f: Vec<&str> = line.split_whitespace().collect();
            if f.len() < 4 || f[0] != "inet" || !iface.starts_with("en") {
                continue;
            }
            let Ok(ip) = f[1].parse::<Ipv4Addr>() else {
                continue;
            };
            let Some(prefix) = mask_prefix(f[3]) else {
                continue;
            };
            if is_lan(ip) && !out.iter().any(|(n, _)| *n == ip) {
                out.push((ip, prefix));
            }
        }
    }
    if out.is_empty() {
        // ifconfig 解析不出来（被裁过的系统之类）：退回一条默认路由所在的 /24
        if let Some(ip) = own_ip() {
            out.push((ip, 24));
        }
    }
    out
}

fn mask_prefix(mask: &str) -> Option<u8> {
    let v = mask.strip_prefix("0x").unwrap_or(mask);
    let bits = u32::from_str_radix(v, 16).ok()?;
    let ones = bits.leading_ones() as u8;
    // 0xffffff00 这类连续掩码才算数
    if ones + bits.trailing_zeros() as u8 == 32 || ones == 32 {
        Some(ones)
    } else {
        None
    }
}

fn hosts_of(net: Ipv4Addr, prefix: u8) -> Vec<Ipv4Addr> {
    let prefix = prefix.min(32);
    let mask: u32 = if prefix == 0 {
        0
    } else {
        u32::MAX << (32 - prefix)
    };
    let base = u32::from(net) & mask;
    let size: u32 = if prefix >= 24 {
        1u32 << (32 - prefix)
    } else {
        512
    };
    let mut out = Vec::with_capacity(size.min(512) as usize);
    for i in 1..size.saturating_sub(1) {
        if out.len() >= 512 {
            break;
        }
        out.push(Ipv4Addr::from(base.wrapping_add(i)));
    }
    out
}

fn same_24(a: Ipv4Addr, b: Ipv4Addr) -> bool {
    u32::from(a) >> 8 == u32::from(b) >> 8
}

/// 私网地址才算「局域网」，公网/回环/自分配（169.254）都不扫
fn is_lan(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    match o {
        [10, ..] => true,
        [172, b, ..] if (16..=31).contains(&b) => true,
        [192, 168, ..] => true,
        _ => false,
    }
}

/// 不发包地拿到「默认路由用的本机地址」：UDP connect 只在本机路由表里查一下
fn own_ip() -> Option<Ipv4Addr> {
    let sock = UdpSocket::bind("0.0.0.0:0").ok()?;
    sock.connect("223.5.5.5:53").ok()?;
    match sock.local_addr().ok()? {
        SocketAddr::V4(a) => Some(*a.ip()),
        _ => None,
    }
}

// ---------------------------------------------------------------- 极简 JSON

fn json_str(text: &str, key: &str) -> Option<String> {
    let pat = format!("\"{key}\":\"");
    let start = text.find(&pat)? + pat.len();
    let rest = &text[start..];
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

fn json_num(text: &str, key: &str) -> Option<u32> {
    let pat = format!("\"{key}\":");
    let start = text.find(&pat)? + pat.len();
    let rest = &text[start..];
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

// ---------------------------------------------------------------- 测试
//
// 没有第二台手机也能验证 /info 那条链路：起一个只说 WS 的服务端冒充手机，
// 用真实的握手 + 文本帧走一遍。
#[cfg(test)]
mod tests {
    use super::*;
    use std::io::{Read, Write};
    use std::net::TcpListener;

    const SAMPLE: &str = r#"{"device":"Xiaomi 14","width":1080,"height":2400,"physWidth":1080,"physHeight":2400,"projection":true,"version":1}"#;

    #[test]
    fn parses_info_payload() {
        assert_eq!(json_str(SAMPLE, "device").as_deref(), Some("Xiaomi 14"));
        assert_eq!(json_num(SAMPLE, "width"), Some(1080));
        assert_eq!(json_num(SAMPLE, "height"), Some(2400));
        assert_eq!(json_str(SAMPLE, "nope"), None);
    }

    #[test]
    fn mask_and_hosts() {
        assert_eq!(mask_prefix("0xffffff00"), Some(24));
        assert_eq!(mask_prefix("0xffff0000"), Some(16));
        assert_eq!(mask_prefix("0xfffffffe"), Some(31)); // /31 是合法的点对点掩码
        assert_eq!(mask_prefix("0xff00ff00"), None); // 不连续，不认

        let hosts = hosts_of(Ipv4Addr::new(192, 168, 2, 136), 24);
        assert_eq!(hosts.len(), 254);
        assert_eq!(hosts.first().copied(), Some(Ipv4Addr::new(192, 168, 2, 1)));
        assert_eq!(hosts.last().copied(), Some(Ipv4Addr::new(192, 168, 2, 254)));

        // 大网段只扫一段，别把 /16 打一遍（1..=510 共 510 个）
        assert_eq!(hosts_of(Ipv4Addr::new(10, 1, 2, 3), 16).len(), 510);
    }

    #[test]
    fn probe_reads_device_from_info() {
        let (addr, _keep) = fake_phone(SAMPLE);
        let stream = TcpStream::connect(addr).expect("连不上测试服务端");
        let dev = probe(Ipv4Addr::LOCALHOST, stream);
        assert_eq!(dev.name, "Xiaomi 14");
        assert_eq!(dev.w, 1080);
        assert_eq!(dev.h, 2400);
        assert_eq!(dev.label(), "127.0.0.1 · Xiaomi 14 · 1080×2400");
    }

    /// 最小 WS 服务端：握手 → 推一条文本帧。返回地址和「别让它被回收」的句柄
    fn fake_phone(payload: &'static str) -> (SocketAddr, thread::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = thread::spawn(move || {
            let Ok((mut sock, _)) = listener.accept() else {
                return;
            };
            let mut buf = Vec::new();
            let mut chunk = [0u8; 1024];
            loop {
                match sock.read(&mut chunk) {
                    Ok(0) | Err(_) => return,
                    Ok(n) => buf.extend_from_slice(&chunk[..n]),
                }
                if buf.windows(4).any(|w| w == b"\r\n\r\n") {
                    break;
                }
            }

            let head = String::from_utf8_lossy(&buf).to_string();
            // 注意别把整行转小写再取值：base64 的 key 是大小写敏感的，
            // 小写了算出来的 accept 对不上，握手必然失败（踩过一次）
            let key = head
                .lines()
                .find_map(|l| {
                    let (name, value) = l.split_once(':')?;
                    name.trim()
                        .eq_ignore_ascii_case("sec-websocket-key")
                        .then(|| value.trim().to_string())
                })
                .expect("客户端没带 Sec-WebSocket-Key");

            let mut msg = key.into_bytes();
            msg.extend_from_slice(b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11");
            let accept = base64(&sha1(&msg));

            let resp = format!(
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: {accept}\r\n\r\n"
            );
            let _ = sock.write_all(resp.as_bytes());

            let body = payload.as_bytes();
            let mut frame = vec![0x81u8];
            if body.len() < 126 {
                frame.push(body.len() as u8);
            } else {
                frame.push(126);
                frame.extend_from_slice(&(body.len() as u16).to_be_bytes());
            }
            frame.extend_from_slice(body);
            let _ = sock.write_all(&frame);
            let _ = sock.flush();
            // 留着连接别立刻断，让客户端把帧读完
            thread::sleep(Duration::from_millis(200));
        });
        (addr, handle)
    }

    fn sha1(msg: &[u8]) -> [u8; 20] {
        let mut h: [u32; 5] = [0x67452301, 0xEFCDAB89, 0x98BADCFE, 0x10325476, 0xC3D2E1F0];
        let mut data = msg.to_vec();
        let bits = (msg.len() as u64) * 8;
        data.push(0x80);
        while data.len() % 64 != 56 {
            data.push(0);
        }
        data.extend_from_slice(&bits.to_be_bytes());

        for block in data.chunks(64) {
            let mut w = [0u32; 80];
            for i in 0..16 {
                w[i] = u32::from_be_bytes([
                    block[i * 4],
                    block[i * 4 + 1],
                    block[i * 4 + 2],
                    block[i * 4 + 3],
                ]);
            }
            for i in 16..80 {
                w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
            }
            let (mut a, mut b, mut c, mut d, mut e) = (h[0], h[1], h[2], h[3], h[4]);
            for (i, wi) in w.iter().enumerate() {
                let (f, k) = match i {
                    0..=19 => ((b & c) | ((!b) & d), 0x5A827999u32),
                    20..=39 => (b ^ c ^ d, 0x6ED9EBA1),
                    40..=59 => ((b & c) | (b & d) | (c & d), 0x8F1BBCDC),
                    _ => (b ^ c ^ d, 0xCA62C1D6),
                };
                let tmp = a
                    .rotate_left(5)
                    .wrapping_add(f)
                    .wrapping_add(e)
                    .wrapping_add(k)
                    .wrapping_add(*wi);
                e = d;
                d = c;
                c = b.rotate_left(30);
                b = a;
                a = tmp;
            }
            h[0] = h[0].wrapping_add(a);
            h[1] = h[1].wrapping_add(b);
            h[2] = h[2].wrapping_add(c);
            h[3] = h[3].wrapping_add(d);
            h[4] = h[4].wrapping_add(e);
        }

        let mut out = [0u8; 20];
        for (i, v) in h.iter().enumerate() {
            out[i * 4..i * 4 + 4].copy_from_slice(&v.to_be_bytes());
        }
        out
    }

    fn base64(data: &[u8]) -> String {
        const T: &[u8; 64] = b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        let mut out = String::new();
        for chunk in data.chunks(3) {
            let b = [chunk[0], *chunk.get(1).unwrap_or(&0), *chunk.get(2).unwrap_or(&0)];
            let n = ((b[0] as u32) << 16) | ((b[1] as u32) << 8) | b[2] as u32;
            out.push(T[(n >> 18) as usize & 63] as char);
            out.push(T[(n >> 12) as usize & 63] as char);
            out.push(if chunk.len() > 1 {
                T[(n >> 6) as usize & 63] as char
            } else {
                '='
            });
            out.push(if chunk.len() > 2 {
                T[n as usize & 63] as char
            } else {
                '='
            });
        }
        out
    }

    #[test]
    fn sha1_matches_known_vector() {
        // "abc" 的 SHA-1，避免上面那个实现自己写错还测不出来
        let got: String = sha1(b"abc").iter().map(|b| format!("{b:02x}")).collect();
        assert_eq!(got, "a9993e364706816aba3e25717850c26c9cd0d89d");
    }
}

