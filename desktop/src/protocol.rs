//! 线上格式编解码。
//!
//! 视频帧：[4B 大端长度][1B flag][H.264 AVCC]
//! 控制事件：首字节 type，后面定长字段，坐标是归一化的 u16。

pub const FLAG_CONFIG: u8 = 0;
pub const FLAG_KEY: u8 = 1;
pub const FLAG_FRAME: u8 = 2;

pub const TYPE_MOVE: u8 = 0x01;
pub const TYPE_DOWN: u8 = 0x02;
pub const TYPE_UP: u8 = 0x03;
pub const TYPE_SCROLL: u8 = 0x04;
pub const TYPE_BACK: u8 = 0x06;
pub const TYPE_HOME: u8 = 0x07;
pub const TYPE_RECENTS: u8 = 0x08;
/// 让手机立刻产一个 IDR。
///
/// 手机端每秒才出一个 I 帧，一旦丢了一个 P 帧，解码器要等到下一个 IDR 才有画面，
/// 表现就是「卡住将近一秒」。桌面端发现「帧在到、但解不出东西」时发这一条，
/// 把恢复时间从最多 1 秒压到两三帧。
///
/// 老版本 APK 不认识这个 type，`parseControl` 会返回 null 直接忽略，不会出错。
pub const TYPE_IDR: u8 = 0x0A;

pub struct Frame<'a> {
    pub flag: u8,
    pub payload: &'a [u8],
}

/// 解析一帧。长度字段与实际 buffer 不符时返回 None，直接丢弃。
pub fn parse_frame(buf: &[u8]) -> Option<Frame<'_>> {
    if buf.len() < 5 {
        return None;
    }
    let len = u32::from_be_bytes([buf[0], buf[1], buf[2], buf[3]]) as usize;
    if 5 + len > buf.len() {
        return None;
    }
    Some(Frame {
        flag: buf[4],
        payload: &buf[5..5 + len],
    })
}

/// AVCC（4 字节长度前缀）转 Annex-B（00 00 00 01 起始码）。
///
/// 为什么要转：FFmpeg 的 h264 解码器默认吃 Annex-B；喂 AVCC 需要在 extradata
/// 里塞 AVCDecoderConfigurationRecord，绕一圈不如直接在这里转，十行代码。
pub fn avcc_to_annexb(avcc: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(avcc.len() + 32);
    let mut i = 0usize;
    while i + 4 <= avcc.len() {
        let n = u32::from_be_bytes([avcc[i], avcc[i + 1], avcc[i + 2], avcc[i + 3]]) as usize;
        i += 4;
        if n == 0 || i + n > avcc.len() {
            break;
        }
        out.extend_from_slice(&[0, 0, 0, 1]);
        out.extend_from_slice(&avcc[i..i + n]);
        i += n;
    }
    out
}

fn put_xy(buf: &mut [u8], at: usize, x: u16, y: u16) {
    buf[at] = (x >> 8) as u8;
    buf[at + 1] = (x & 0xFF) as u8;
    buf[at + 2] = (y >> 8) as u8;
    buf[at + 3] = (y & 0xFF) as u8;
}

pub fn move_event(x: u16, y: u16) -> Vec<u8> {
    let mut b = vec![0u8; 5];
    b[0] = TYPE_MOVE;
    put_xy(&mut b, 1, x, y);
    b
}

pub fn button_event(down: bool, button: u8, x: u16, y: u16) -> Vec<u8> {
    let mut b = vec![0u8; 6];
    b[0] = if down { TYPE_DOWN } else { TYPE_UP };
    b[1] = button;
    put_xy(&mut b, 2, x, y);
    b
}

pub fn scroll_event(dir: i8, x: u16, y: u16) -> Vec<u8> {
    let mut b = vec![0u8; 6];
    b[0] = TYPE_SCROLL;
    b[1] = dir as u8;
    put_xy(&mut b, 2, x, y);
    b
}

pub fn simple_event(t: u8) -> Vec<u8> {
    vec![t]
}

/// 请求一帧 IDR（关键帧）。无参数。
pub fn idr_event() -> Vec<u8> {
    simple_event(TYPE_IDR)
}
