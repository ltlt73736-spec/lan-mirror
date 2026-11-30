//! PC 端客户端：SDL2 开窗 + 渲染，鼠标键盘事件回传给手机。
//!
//! 线程模型只有两条：
//!   主线程   SDL 事件循环 + 纹理上传 + 渲染（SDL 的 renderer 不是线程安全的，只能在这）
//!   视频线程 WebSocket 收流 → FFmpeg 解码 → 丢进共享槽位（只保留最新一帧）
//!   控制线程 从 channel 收事件 → 写回 /control

mod decode;
mod net;
mod protocol;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};
use sdl2::event::{Event, WindowEvent};
use sdl2::keyboard::{Keycode, Mod};
use sdl2::mouse::MouseButton;
use sdl2::pixels::{Color, PixelFormatEnum};
use sdl2::rect::Rect;
use sdl2::render::{Canvas, Texture};
use sdl2::video::Window;

const INIT_W: u32 = 480;
const INIT_H: u32 = 854;

fn main() -> Result<()> {
    let host = match std::env::args().nth(1) {
        Some(h) => h,
        None => {
            eprintln!("用法: lan-mirror-desktop <手机IP>");
            eprintln!("例:   lan-mirror-desktop 192.168.1.23");
            std::process::exit(2);
        }
    };
    let host = host
        .trim()
        .trim_start_matches("ws://")
        .trim_end_matches('/')
        .to_string();

    decode::init()?;

    let sdl = sdl2::init().map_err(|e| anyhow!(e))?;
    let video_subsystem = sdl.video().map_err(|e| anyhow!(e))?;

    let window = video_subsystem
        .window("lan-mirror", INIT_W, INIT_H)
        .position_centered()
        .resizable()
        .build()
        .map_err(|e| anyhow!(e))?;

    let mut canvas = window
        .into_canvas()
        .accelerated()
        .present_vsync()
        .build()
        .map_err(|e| anyhow!(e))?;

    // texture_creator 内部是 Rc，不借用 canvas，所以之后 canvas 还能可变借用
    let creator = canvas.texture_creator();
    let mut texture: Option<Texture> = None;

    let latest: net::LatestFrame = Arc::new(Mutex::new(None));
    let stop = Arc::new(AtomicBool::new(false));
    let (tx, rx) = mpsc::channel::<Vec<u8>>();

    let video_thread = net::spawn_video(host.clone(), latest.clone(), stop.clone());
    let control_thread = net::spawn_control(host.clone(), rx, stop.clone());

    let mut pump = sdl.event_pump().map_err(|e| anyhow!(e))?;

    let mut vid_w = 0u32;
    let mut vid_h = 0u32;
    let mut dragging = false;
    let mut pending_move: Option<(u16, u16)> = None;
    let mut last_mouse = (0i32, 0i32);
    let mut window_sized = false;

    let mut frame_count = 0u32;
    let mut fps_mark = Instant::now();
    let mut running = true;

    while running {
        for event in pump.poll_iter() {
            match event {
                Event::Quit { .. } => running = false,

                Event::KeyDown {
                    keycode: Some(Keycode::Escape),
                    ..
                } => {
                    let _ = tx.send(protocol::simple_event(protocol::TYPE_BACK));
                }

                Event::KeyDown {
                    keycode: Some(key),
                    keymod,
                    ..
                } => {
                    let cmd = keymod & (Mod::LGUIMOD | Mod::RGUIMOD | Mod::LCTRLMOD | Mod::RCTRLMOD);
                    if key == Keycode::Q && cmd != Mod::NONE {
                        running = false;
                    } else if key == Keycode::Home {
                        let _ = tx.send(protocol::simple_event(protocol::TYPE_HOME));
                    } else if key == Keycode::Tab && cmd != Mod::NONE {
                        let _ = tx.send(protocol::simple_event(protocol::TYPE_RECENTS));
                    }
                }

                Event::MouseButtonDown { mouse_btn, x, y, .. } => {
                    let (nx, ny) = current_viewport(&canvas, vid_w, vid_h).to_norm(x, y);
                    last_mouse = (x, y);
                    match mouse_btn {
                        MouseButton::Left => {
                            dragging = true;
                            let _ = tx.send(protocol::button_event(true, 0, nx, ny));
                        }
                        MouseButton::Right => {
                            let _ = tx.send(protocol::simple_event(protocol::TYPE_BACK));
                        }
                        MouseButton::Middle => {
                            let _ = tx.send(protocol::simple_event(protocol::TYPE_HOME));
                        }
                        _ => {}
                    }
                }

                Event::MouseButtonUp { mouse_btn, x, y, .. } => {
                    if mouse_btn == MouseButton::Left && dragging {
                        dragging = false;
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h).to_norm(x, y);
                        let _ = tx.send(protocol::button_event(false, 0, nx, ny));
                    }
                }

                Event::MouseMotion { x, y, .. } => {
                    last_mouse = (x, y);
                    if dragging {
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h).to_norm(x, y);
                        pending_move = Some((nx, ny));
                    }
                }

                Event::MouseWheel { y, .. } => {
                    if y != 0 {
                        let (nx, ny) =
                            current_viewport(&canvas, vid_w, vid_h).to_norm(last_mouse.0, last_mouse.1);
                        let dir: i8 = if y > 0 { 1 } else { -1 };
                        let _ = tx.send(protocol::scroll_event(dir, nx, ny));
                    }
                }

                // 鼠标拖到窗口外松开时收不到 MouseButtonUp，
                // 不补这一下手机端会一直卡在「按下」状态，下一次点击才恢复
                Event::Window {
                    win_event: WindowEvent::Leave,
                    ..
                } => {
                    if dragging {
                        dragging = false;
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h)
                            .to_norm(last_mouse.0, last_mouse.1);
                        let _ = tx.send(protocol::button_event(false, 0, nx, ny));
                    }
                }

                _ => {}
            }
        }

        // 鼠标移动每轮最多发一次，避免把 control 通道灌满
        if let Some((nx, ny)) = pending_move.take() {
            let _ = tx.send(protocol::move_event(nx, ny));
        }

        // 取最新一帧
        let mut got_frame = false;
        if let Ok(mut slot) = latest.lock() {
            if let Some(frame) = slot.take() {
                if texture.is_none() || frame.width != vid_w || frame.height != vid_h {
                    vid_w = frame.width;
                    vid_h = frame.height;
                    match creator.create_texture_streaming(PixelFormatEnum::IYUV, vid_w, vid_h) {
                        Ok(t) => texture = Some(t),
                        Err(e) => {
                            eprintln!("建纹理失败 {vid_w}x{vid_h}: {e}");
                            vid_w = 0;
                            vid_h = 0;
                        }
                    }
                }
                if let Some(t) = texture.as_mut() {
                    // 数据已经在 decode.rs 里剥成紧凑排列，pitch 就等于宽度
                    let pitch_y = frame.width as usize;
                    let pitch_uv = (frame.width / 2) as usize;
                    if let Err(e) = t.update_yuv(
                        None::<Rect>,
                        &frame.y,
                        pitch_y,
                        &frame.u,
                        pitch_uv,
                        &frame.v,
                        pitch_uv,
                    ) {
                        eprintln!("更新纹理: {e}");
                    } else {
                        got_frame = true;
                    }
                }
            }
        }

        // 第一帧到了之后把窗口调成手机的比例
        if !window_sized && vid_w > 0 && vid_h > 0 {
            window_sized = true;
            if let Ok((_, wh)) = canvas.output_size() {
                let scale = wh as f32 / vid_h as f32;
                let nw = (vid_w as f32 * scale).round() as u32;
                if (200..=2400).contains(&nw) {
                    let _ = canvas.window_mut().set_size(nw, wh);
                }
            }
        }

        canvas.set_draw_color(Color::RGB(10, 12, 16));
        canvas.clear();

        if texture.is_some() && vid_w > 0 && vid_h > 0 {
            let vp = current_viewport(&canvas, vid_w, vid_h);
            if let Some(t) = &texture {
                let _ = canvas.copy(t, None, Some(vp.to_rect()));
            }
        }

        canvas.present();

        if got_frame {
            frame_count += 1;
        }

        let elapsed = fps_mark.elapsed();
        if elapsed >= Duration::from_secs(1) {
            let fps = frame_count as f32 / elapsed.as_secs_f32();
            let title = if vid_w > 0 {
                format!("lan-mirror · {vid_w}×{vid_h} · {fps:.0} fps · {host}")
            } else {
                format!("lan-mirror · 等待画面 · {host}")
            };
            let _ = canvas.window_mut().set_title(&title);
            frame_count = 0;
            fps_mark = Instant::now();
        }

        std::thread::sleep(Duration::from_millis(2));
    }

    stop.store(true, Ordering::Relaxed);
    let _ = video_thread.join();
    let _ = control_thread.join();
    Ok(())
}

fn current_viewport(canvas: &Canvas<Window>, vid_w: u32, vid_h: u32) -> Viewport {
    let (ww, wh) = canvas.output_size().unwrap_or((INIT_W, INIT_H));
    Viewport::compute(ww, wh, vid_w, vid_h)
}

/// 视频按比例居中显示，周围留黑边。鼠标坐标要按这个映射反推，
/// 否则点到黑边上会算成屏幕边缘。
struct Viewport {
    dx: f32,
    dy: f32,
    dw: f32,
    dh: f32,
}

impl Viewport {
    fn compute(win_w: u32, win_h: u32, vid_w: u32, vid_h: u32) -> Self {
        if vid_w == 0 || vid_h == 0 {
            return Self {
                dx: 0.0,
                dy: 0.0,
                dw: win_w as f32,
                dh: win_h as f32,
            };
        }
        let scale = (win_w as f32 / vid_w as f32).min(win_h as f32 / vid_h as f32);
        let dw = vid_w as f32 * scale;
        let dh = vid_h as f32 * scale;
        Self {
            dx: (win_w as f32 - dw) / 2.0,
            dy: (win_h as f32 - dh) / 2.0,
            dw,
            dh,
        }
    }

    fn to_norm(&self, mx: i32, my: i32) -> (u16, u16) {
        if self.dw <= 0.0 || self.dh <= 0.0 {
            return (0, 0);
        }
        let x = ((mx as f32 - self.dx) / self.dw).clamp(0.0, 1.0);
        let y = ((my as f32 - self.dy) / self.dh).clamp(0.0, 1.0);
        (
            (x * 65535.0).round() as u16,
            (y * 65535.0).round() as u16,
        )
    }

    fn to_rect(&self) -> Rect {
        Rect::new(
            self.dx.round() as i32,
            self.dy.round() as i32,
            self.dw.round().max(1.0) as u32,
            self.dh.round().max(1.0) as u32,
        )
    }
}
