//! PC 端客户端：SDL2 开窗 + 渲染，鼠标键盘事件回传给手机。
//!
//! 线程模型只有两条：
//!   主线程   SDL 事件循环 + 纹理上传 + 渲染（SDL 的 renderer 不是线程安全的，只能在这）
//!   视频线程 WebSocket 收流 → FFmpeg 解码 → 丢进共享槽位（只保留最新一帧）
//!   控制线程 从 channel 收事件 → 写回 /control
//!
//! 窗口可以「钉」在最前面（Cmd+P），并支持无边框（Cmd+B）；
//! 无边框时用 Cmd + 左键拖拽移动窗口，位置和状态会记在本地，下次启动还原。

mod decode;
mod net;
mod protocol;
mod ui;

use std::fs;
use std::path::PathBuf;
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
use sdl2::video::{Window, WindowPos};

const INIT_W: u32 = 480;
const INIT_H: u32 = 854;

/// 点在窗口上的修饰键：Cmd（macOS）/ Ctrl（其它平台）都算
const MOD_CMD: Mod = Mod::LGUIMOD.union(Mod::RGUIMOD).union(Mod::LCTRLMOD).union(Mod::RCTRLMOD);

fn main() -> Result<()> {
    let opts = parse_options();
    let host = opts
        .host
        .trim()
        .trim_start_matches("ws://")
        .trim_end_matches('/')
        .to_string();

    decode::init()?;

    let sdl = sdl2::init().map_err(|e| anyhow!(e))?;
    let video_subsystem = sdl.video().map_err(|e| anyhow!(e))?;

    // 上次退出时的窗口状态；--no-pin / --no-frameless 可以强制关掉
    let saved = load_state();
    let mut pinned = if opts.no_pin {
        false
    } else {
        opts.pin || saved.map_or(false, |s| s.pinned)
    };
    let mut frameless = if opts.no_frameless {
        false
    } else {
        opts.frameless || saved.map_or(false, |s| s.frameless)
    };
    let (init_w, init_h) = saved.map_or((INIT_W, INIT_H), |s| (s.w, s.h));

    let mut builder = video_subsystem.window("lan-mirror", init_w, init_h);
    builder.position_centered().resizable();
    if pinned {
        builder.always_on_top();
    }
    if frameless {
        builder.borderless();
    }
    let mut window = builder.build().map_err(|e| anyhow!(e))?;

    if let Some(s) = saved {
        let (x, y) = clamp_to_display(&video_subsystem, s.x, s.y, s.w, s.h);
        window.set_position(WindowPos::Positioned(x), WindowPos::Positioned(y));
    }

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
    let status: net::Status = Arc::new(Mutex::new("连接中…".to_string()));
    let (tx, rx) = mpsc::channel::<Vec<u8>>();

    let video_thread = net::spawn_video(
        host.clone(),
        latest.clone(),
        stop.clone(),
        status.clone(),
    );
    let control_thread = net::spawn_control(host.clone(), rx, stop.clone());

    let mut pump = sdl.event_pump().map_err(|e| anyhow!(e))?;

    let mut vid_w = 0u32;
    let mut vid_h = 0u32;
    let mut dragging = false;
    let mut pending_move: Option<(u16, u16)> = None;
    let mut last_mouse = (0i32, 0i32);
    // 还原过尺寸就别再按视频比例改窗口大小，否则用户调好的大小会被吃掉
    let mut window_sized = saved.is_some();
    // Cmd + 左键拖窗：记录 (鼠标起点 x, y, 窗口起点 x, y)
    let mut win_drag: Option<(i32, i32, i32, i32)> = None;
    // 当前按住的修饰键（鼠标事件里拿不到，从键盘事件同步）
    let mut mod_state = Mod::empty();
    // 鼠标是否停在右上角的钉住开关上
    let mut hover_pin = false;

    let mut frame_count = 0u32;
    let mut fps_mark = Instant::now();
    let mut running = true;

    println!("目标 {host}");
    println!("右上角开关 = 钉住/取消；Cmd+P 同效，Cmd+B 切有框无框，Cmd+左键拖窗，Cmd+Q 退出");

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

                // 鼠标事件里不带修饰键，只能自己跟踪
                Event::KeyDown {
                    keycode, keymod, ..
                } => {
                    mod_state = keymod;
                    if let Some(key) = keycode {
                        let cmd = keymod & MOD_CMD;
                        if key == Keycode::Q && !cmd.is_empty() {
                            running = false;
                        } else if key == Keycode::P && !cmd.is_empty() {
                            // 「钉在桌面」= 窗口提到 NSFloatingWindowLevel，压在其他窗口上面
                            pinned = !pinned;
                            canvas.window_mut().set_always_on_top(pinned);
                            persist(&canvas, pinned, frameless);
                        } else if key == Keycode::B && !cmd.is_empty() {
                            frameless = !frameless;
                            canvas.window_mut().set_bordered(!frameless);
                            persist(&canvas, pinned, frameless);
                        } else if key == Keycode::Home {
                            let _ = tx.send(protocol::simple_event(protocol::TYPE_HOME));
                        } else if key == Keycode::Tab && !cmd.is_empty() {
                            let _ = tx.send(protocol::simple_event(protocol::TYPE_RECENTS));
                        }
                    }
                }

                Event::KeyUp { keymod, .. } => {
                    mod_state = keymod;
                }

                // 切走时按住 Cmd 再松手，KeyUp 就收不到了，必须清掉
                Event::Window {
                    win_event: WindowEvent::FocusLost,
                    ..
                } => {
                    mod_state = Mod::empty();
                }

                Event::MouseButtonDown {
                    mouse_btn, x, y, ..
                } => {
                    let pin_btn = ui::pin_button(&canvas);
                    // 无边框窗口没有标题栏，唯一的挪窗手段就是 Cmd + 左键拖
                    let gui = mod_state & (Mod::LGUIMOD | Mod::RGUIMOD);
                    if mouse_btn == MouseButton::Left && ui::hit(pin_btn, x, y) {
                        // 点开关：只切置顶，不要把这一下当成手机上的点击
                        pinned = !pinned;
                        canvas.window_mut().set_always_on_top(pinned);
                        persist(&canvas, pinned, frameless);
                    } else if mouse_btn == MouseButton::Left && !gui.is_empty() {
                        let (wx, wy) = canvas.window().position();
                        win_drag = Some((x, y, wx, wy));
                    } else {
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
                }

                Event::MouseButtonUp { mouse_btn, x, y, .. } => {
                    if mouse_btn == MouseButton::Left && win_drag.is_some() {
                        // 拖窗结束：不要冒出一个点击把手机点一下
                        win_drag = None;
                        persist(&canvas, pinned, frameless);
                    } else if mouse_btn == MouseButton::Left && dragging {
                        dragging = false;
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h).to_norm(x, y);
                        let _ = tx.send(protocol::button_event(false, 0, nx, ny));
                    }
                }

                Event::MouseMotion { x, y, .. } => {
                    last_mouse = (x, y);
                    hover_pin = ui::hit(ui::pin_button(&canvas), x, y);
                    if let Some((mx0, my0, wx0, wy0)) = win_drag {
                        canvas.window_mut().set_position(
                            WindowPos::Positioned(wx0 + (x - mx0)),
                            WindowPos::Positioned(wy0 + (y - my0)),
                        );
                    } else if dragging {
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
                    hover_pin = false;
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

        // 右上角的钉住开关画在视频之上，随时可点
        let pin_btn = ui::pin_button(&canvas);
        ui::draw_pin_button(&mut canvas, pin_btn, pinned, hover_pin);

        canvas.present();

        if got_frame {
            frame_count += 1;
        }

        let elapsed = fps_mark.elapsed();
        if elapsed >= Duration::from_secs(1) {
            let fps = frame_count as f32 / elapsed.as_secs_f32();
            let pin_tag = if pinned { " · 已钉住" } else { "" };
            let title = if vid_w > 0 {
                format!("lan-mirror · {vid_w}×{vid_h} · {fps:.0} fps{pin_tag} · {host}")
            } else {
                // 没有画面时把视频线程的状态摆在标题上：
                // 「连不上」和「收到了 SPS/PPS 但解不出」是两类完全不同的问题
                let s = status.lock().map(|g| g.clone()).unwrap_or_default();
                format!("lan-mirror · {s}{pin_tag} · {host}")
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
    persist(&canvas, pinned, frameless);
    Ok(())
}

// ---------------------------------------------------------------- 启动参数

struct Options {
    host: String,
    pin: bool,
    frameless: bool,
    no_pin: bool,
    no_frameless: bool,
}

fn print_usage() {
    eprintln!("用法: lan-mirror-desktop <手机IP> [选项]");
    eprintln!();
    eprintln!("选项:");
    eprintln!("  -p, --pin          启动即钉住（窗口置顶）");
    eprintln!("  -f, --frameless    无边框，配合 --pin 当桌面小窗用");
    eprintln!("      --no-pin       忽略上次记住的状态，强制不置顶");
    eprintln!("      --no-frameless 忽略上次记住的状态，强制带边框");
    eprintln!("  -h, --help         显示本帮助");
    eprintln!();
    eprintln!("窗口内操作:");
    eprintln!("  右上角的开关        点一下 = 钉住/取消钉住（状态会记住）");
    eprintln!("  Cmd+P / Cmd+B       钉住 / 有框无框");
    eprintln!("  Cmd+左键拖拽        移动窗口（无边框时唯一的挪窗方式）");
    eprintln!("  Cmd+Q              退出");
    eprintln!();
    eprintln!("例: lan-mirror-desktop 192.168.1.23 --pin --frameless");
}

fn parse_options() -> Options {
    let mut host: Option<String> = None;
    let mut pin = false;
    let mut frameless = false;
    let mut no_pin = false;
    let mut no_frameless = false;

    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "-h" | "--help" => {
                print_usage();
                std::process::exit(0);
            }
            "-p" | "--pin" => pin = true,
            "-f" | "--frameless" => frameless = true,
            "--no-pin" => no_pin = true,
            "--no-frameless" => no_frameless = true,
            other if other.starts_with('-') => {
                eprintln!("未知参数: {other}");
                print_usage();
                std::process::exit(2);
            }
            other => {
                if host.is_some() {
                    eprintln!("只接受一个手机 IP，多余的参数: {other}");
                    std::process::exit(2);
                }
                host = Some(other.to_string());
            }
        }
    }

    let Some(host) = host else {
        print_usage();
        std::process::exit(2);
    };

    Options {
        host,
        pin,
        frameless,
        no_pin,
        no_frameless,
    }
}

// ---------------------------------------------------------------- 窗口状态持久化

#[derive(Clone, Copy)]
struct WindowState {
    x: i32,
    y: i32,
    w: u32,
    h: u32,
    pinned: bool,
    frameless: bool,
}

/// 放 Application Support 而不是项目目录：这是运行期状态，不该进仓库
fn state_path() -> Option<PathBuf> {
    let home = std::env::var_os("HOME")?;
    Some(
        PathBuf::from(home)
            .join("Library")
            .join("Application Support")
            .join("lan-mirror")
            .join("window.txt"),
    )
}

fn load_state() -> Option<WindowState> {
    let text = fs::read_to_string(state_path()?).ok()?;
    let mut it = text.split_whitespace();
    let x: i32 = it.next()?.parse().ok()?;
    let y: i32 = it.next()?.parse().ok()?;
    let w: u32 = it.next()?.parse().ok()?;
    let h: u32 = it.next()?.parse().ok()?;
    let pinned = it.next()? == "1";
    let frameless = it.next()? == "1";
    // 明显不合理的尺寸直接丢掉，避免手改坏了文件导致窗口开不出来
    if !(120..=8000).contains(&w) || !(160..=8000).contains(&h) {
        return None;
    }
    Some(WindowState {
        x,
        y,
        w,
        h,
        pinned,
        frameless,
    })
}

fn save_state(s: WindowState) {
    let Some(path) = state_path() else { return };
    if let Some(dir) = path.parent() {
        let _ = fs::create_dir_all(dir);
    }
    let text = format!(
        "{} {} {} {} {} {}\n",
        s.x, s.y, s.w, s.h, s.pinned as u8, s.frameless as u8
    );
    let _ = fs::write(path, text);
}

fn persist(canvas: &Canvas<Window>, pinned: bool, frameless: bool) {
    let (x, y) = canvas.window().position();
    let (w, h) = canvas.window().size();
    save_state(WindowState {
        x,
        y,
        w,
        h,
        pinned,
        frameless,
    });
}

/// 保证窗口至少有一角留在屏幕内：换显示器或改分辨率后，
/// 上次记的坐标可能落在屏幕外，那样窗口就「消失」了。
fn clamp_to_display(video: &sdl2::VideoSubsystem, x: i32, y: i32, w: u32, h: u32) -> (i32, i32) {
    let Ok(b) = video.display_bounds(0) else {
        return (x, y);
    };
    let min_x = b.x() - w as i32 + 120;
    let max_x = b.x() + b.width() as i32 - 120;
    let min_y = b.y() - h as i32 + 80;
    let max_y = b.y() + b.height() as i32 - 80;

    let cx = if min_x <= max_x {
        x.max(min_x).min(max_x)
    } else {
        x
    };
    let cy = if min_y <= max_y {
        y.max(min_y).min(max_y)
    } else {
        y
    };
    (cx, cy)
}

// ---------------------------------------------------------------- 渲染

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
