//! FFmpeg 解码封装。
//!
//! 走软解而不是 VideoToolbox：h264 软解在 M 系列芯片上 1080p60 只占单核三成，
//! 换来的是输出格式固定 YUV420P，SDL 可以直喂 IYUV 纹理，渲染路径最短。
//! 硬解输出 NV12，还要多一次格式分支。

use anyhow::{anyhow, Result};
use ffmpeg::format::Pixel;
use ffmpeg_next as ffmpeg;

use crate::protocol::{avcc_to_annexb, FLAG_CONFIG, FLAG_KEY};

pub struct DecodedFrame {
    pub y: Vec<u8>,
    pub u: Vec<u8>,
    pub v: Vec<u8>,
    pub width: u32,
    pub height: u32,
}

/// 全局初始化，进程里只调一次
pub fn init() -> Result<()> {
    ffmpeg::init().map_err(|e| anyhow!("ffmpeg 初始化失败: {e}"))
}

pub struct Decoder {
    inner: ffmpeg::decoder::Video,
    config: Option<Vec<u8>>,
    frame: ffmpeg::frame::Video,
}

impl Decoder {
    pub fn new() -> Result<Self> {
        let codec = ffmpeg::decoder::find(ffmpeg::codec::Id::H264)
            .ok_or_else(|| anyhow!("找不到 H.264 解码器，检查 ffmpeg 是否装全"))?;
        let mut ctx = ffmpeg::codec::context::Context::new_with_codec(codec);

        // ---- 低延迟两件事，缺一不可 ----
        //
        // 1) 关掉「帧级」多线程。FFmpeg 默认按 CPU 核数开帧级线程（thread_type=FRAME），
        //    每个线程手里都要先攒住一帧、凑够流水线才往后传 —— 8 核就等于凭空多出
        //    8 帧延迟，60fps 下 130ms 起步。这正是「画面慢半拍」的主要来源。
        //    改用 slice 线程：同一帧内的多个 slice 并行，解完立刻交出，不排队。
        //    （手机端编码器多是一帧一个 slice，等于单线程解码；720p 单核几毫秒就够。）
        // 2) AV_CODEC_FLAG_LOW_DELAY：告诉解码器不要为了重排/VBV 预读而压着帧，
        //    有帧立刻吐。
        let mut threading = ffmpeg::codec::threading::Config::count(4);
        threading.kind = ffmpeg::codec::threading::Type::Slice;
        ctx.set_threading(threading);
        ctx.set_flags(ffmpeg::codec::Flags::LOW_DELAY);

        let inner = ctx
            .decoder()
            .video()
            .map_err(|e| anyhow!("打开解码器失败: {e}"))?;

        Ok(Self {
            inner,
            config: None,
            frame: ffmpeg::frame::Video::empty(),
        })
    }

    /// 是否已经拿到 SPS/PPS。没拿到时解码必然全是 "non-existing PPS"，
    /// 用来给窗口标题一个比「等待画面」更准确的说法。
    pub fn has_config(&self) -> bool {
        self.config.is_some()
    }

    /// 喂一帧，解出来的帧追加到 out。
    ///
    /// 关键帧会把缓存的 SPS/PPS 拼在前面一起送——这样连接中途接上、或者丢过包之后，
    /// 解码器都能从下一个 I 帧自己重建，不需要重连。
    pub fn push(&mut self, flag: u8, payload: &[u8], out: &mut Vec<DecodedFrame>) -> Result<()> {
        if flag == FLAG_CONFIG {
            let annexb = avcc_to_annexb(payload);
            if annexb.is_empty() {
                return Ok(());
            }
            // config 必须**立刻**喂给解码器，不能只存起来等关键帧。
            // 原因：手机端靠 BUFFER_FLAG_KEY_FRAME 判断关键帧，但部分编码器
            // （华为 Kirin 实测）并不给 IDR 打这个标记，于是 FLAG_KEY 永不出现，
            // SPS/PPS 就永远送不进解码器——表现是刷屏 "non-existing PPS 0 referenced"。
            // SPS/PPS 单独作为一包喂进去是合法的，h264 解码器会自己存起来。
            self.config = Some(annexb.clone());
            let packet = ffmpeg::Packet::copy(&annexb);
            match self.inner.send_packet(&packet) {
                Ok(()) => {}
                Err(ffmpeg::Error::Other { errno })
                    if errno == ffmpeg::util::error::EAGAIN => {}
                // 配置包解不出画面，报错不必上抛
                Err(_) => {}
            }
            let _ = self.inner.receive_frame(&mut self.frame);
            return Ok(());
        }

        let mut annexb = avcc_to_annexb(payload);
        if flag == FLAG_KEY {
            if let Some(cfg) = &self.config {
                let mut merged = Vec::with_capacity(cfg.len() + annexb.len());
                merged.extend_from_slice(cfg);
                merged.extend_from_slice(&annexb);
                annexb = merged;
            }
        }
        if annexb.is_empty() {
            return Ok(());
        }

        let packet = ffmpeg::Packet::copy(&annexb);
        match self.inner.send_packet(&packet) {
            Ok(()) => {}
            // EAGAIN = 解码器还在吃上一批，丢掉这帧，等下一个 I 帧补回来
            Err(ffmpeg::Error::Other { errno }) if errno == ffmpeg::util::error::EAGAIN => {
                return Ok(());
            }
            Err(e) => return Err(anyhow!("send_packet: {e}")),
        }

        while self.inner.receive_frame(&mut self.frame).is_ok() {
            let w = self.frame.width();
            let h = self.frame.height();
            if w == 0 || h == 0 {
                continue;
            }
            if self.frame.format() != Pixel::YUV420P {
                continue;
            }

            let y = pack_plane(&self.frame, 0, w as usize, h as usize);
            let u = pack_plane(&self.frame, 1, (w / 2) as usize, (h / 2) as usize);
            let v = pack_plane(&self.frame, 2, (w / 2) as usize, (h / 2) as usize);

            out.push(DecodedFrame {
                y,
                u,
                v,
                width: w,
                height: h,
            });
        }

        Ok(())
    }
}

/// FFmpeg 的帧按 stride 对齐，每行尾部有 padding，
/// SDL 的 update_yuv 要求紧凑排列，所以逐行剥掉。
fn pack_plane(frame: &ffmpeg::frame::Video, plane: usize, w: usize, h: usize) -> Vec<u8> {
    let stride = frame.stride(plane);
    let data = frame.data(plane);

    if stride == w {
        let need = w * h;
        let end = need.min(data.len());
        let mut out = data[..end].to_vec();
        out.resize(need, 0);
        return out;
    }

    let mut out = Vec::with_capacity(w * h);
    for row in 0..h {
        let start = row * stride;
        if start >= data.len() {
            break;
        }
        let end = (start + w).min(data.len());
        out.extend_from_slice(&data[start..end]);
    }
    out.resize(w * h, 0);
    out
}
