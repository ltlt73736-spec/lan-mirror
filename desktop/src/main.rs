//! PC 端客户端：SDL2 开窗 + 渲染，鼠标键盘事件回传给手机。
//!
//! 线程模型只有两条：
//!   主线程   SDL 事件循环 + 纹理上传 + 渲染（SDL 的 renderer 不是线程安全的，只能在这）
//!   视频线程 WebSocket 收流 → FFmpeg 解码 → 丢进共享槽位（只保留最新一帧）
//!   控制线程 从 channel 收事件 → 写回 /control
//!
//! 窗口可以「钉」在最前面（Cmd+P），并支持无边框（Cmd+B）；
//! 无边框时右上角带 ×/—/钉住 三颗按钮（带边框时系统红绿灯就够了），
//! 用 Cmd + 左键拖拽移动窗口，位置和状态会记在本地，下次启动还原。

mod decode;
mod discover;
mod net;
mod protocol;
mod ui;

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use anyhow::{anyhow, Result};
use sdl2::event::{Event, WindowEvent};
use sdl2::keyboard::{Keycode, Mod};
use sdl2::mouse::MouseButton;
use sdl2::pixels::{Color, PixelFormatEnum};
use sdl2::rect::Rect;
use sdl2::render::{Canvas, ScaleMode, Texture};
use sdl2::video::{Window, WindowPos};

const INIT_W: u32 = 480;
const INIT_H: u32 = 854;

/// 点在窗口上的修饰键：Cmd（macOS）/ Ctrl（其它平台）都算
const MOD_CMD: Mod = Mod::LGUIMOD.union(Mod::RGUIMOD).union(Mod::LCTRLMOD).union(Mod::RCTRLMOD);

/// 鼠标落在哪颗控件上：右上角那一排优先，没命中再问底部导航栏。
/// 两处都要用，抽出来免得判断顺序在两边写岔（顺序错了会出现「看到高亮但点不动」）。
fn hot_at(canvas: &Canvas<Window>, frameless: bool, nav_visible: bool, x: i32, y: i32) -> ui::Hot {
    let top = ui::Bar::new(canvas, frameless).hot(x, y);
    if top != ui::Hot::None {
        return top;
    }
    if nav_visible {
        ui::Nav::new(canvas).hot(x, y)
    } else {
        ui::Hot::None
    }
}

fn main() -> Result<()> {
    let opts = parse_options();

    // 有命令行参数就用它；否则用上次连过的地址。
    // 两个都没有就留空——窗口起来之后自己扫局域网，找到谁连谁。
    // 「手机换了 IP」这件事靠扫描解决，不靠用户记地址。
    let host = match opts.host {
        Some(h) => normalize_host(&h),
        None => load_last_host().unwrap_or_default(),
    };
    if !host.is_empty() {
        save_last_host(&host);
    }

    // 只想看看「手机在哪」的时候用：扫一遍打印出来就退出，不开窗、不初始化 SDL
    if opts.scan {
        let started = Instant::now();
        let devices = discover::scan(&host);
        println!(
            "扫描 {:.1}s，找到 {} 台：",
            started.elapsed().as_secs_f32(),
            devices.len()
        );
        for d in &devices {
            println!("  {}", d.label());
        }
        return Ok(());
    }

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

    // 默认不开 vsync：开着的话每帧都要等到下一个场消隐，画面最多晚 16ms 才上屏。
    // 投屏本来就是「延迟敏感、撕裂无所谓」，所以默认 immediate + 有帧才重绘；
    // 万一看着撕裂难受，加 --vsync 回到垂直同步。
    let mut canvas_builder = window.into_canvas().accelerated();
    if opts.vsync {
        canvas_builder = canvas_builder.present_vsync();
    }
    let mut canvas = canvas_builder.build().map_err(|e| anyhow!(e))?;

    // texture_creator 内部是 Rc，不借用 canvas，所以之后 canvas 还能可变借用
    let creator = canvas.texture_creator();
    let mut texture: Option<Texture> = None;

    let latest: net::LatestFrame = Arc::new(Mutex::new(None));
    let stop = Arc::new(AtomicBool::new(false));
    let status: net::Status = Arc::new(Mutex::new("连接中…".to_string()));
    let cost: net::DecodeCost = Arc::new(AtomicU32::new(0));
    // 卡顿归因：断流次数 / 最长断流 / 等 IDR 次数，标题上直接看
    let link = Arc::new(net::LinkStats::default());
    let (tx, rx) = mpsc::channel::<Vec<u8>>();
    // 目标地址共享给两条线程，Cmd+I 换设备时改这里就够了
    let target = net::Target::new(host.clone());

    let video_thread = net::spawn_video(
        target.clone(),
        latest.clone(),
        stop.clone(),
        status.clone(),
        cost.clone(),
        link.clone(),
        // 视频线程也要能发东西：发现「帧在到但解不出」时向手机要一帧 IDR
        tx.clone(),
    );
    let control_thread = net::spawn_control(target.clone(), rx, stop.clone());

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
    // 鼠标压在哪一颗按钮上（None = 不在按钮上），只存枚举，画的时候不用再算
    let mut hot = ui::Hot::None;
    // 底部导航栏（返回/主页/最近任务）。Cmd+N 收起，免得挡住画面最底下一行
    let mut nav_visible = true;
    // 关掉 vsync 后不能再无脑刷：只有「有新帧 / 按钮高亮变了 / 窗口要重画」才 present
    let mut last_hot = ui::Hot::None;
    let mut repaint = true;
    // MOVE 限流：手机端现在是真·跟手，60~120Hz 足够；每 8ms 最多一条。
    // 不限的话关了 vsync 主循环能跑到几百 Hz，把控制连接灌满
    let mut last_move_at = Instant::now() - Duration::from_secs(1);
    // 滚轮合并：每一格都单独发一次，手机端就会排一长串 140ms 的滑动（滚 3 格 = 卡 0.4 秒）。
    // 攒 70ms 合成一条，条数放在 dir 里，手机端按条数放大距离
    let mut wheel_accum: i32 = 0;
    let mut last_wheel_at = Instant::now() - Duration::from_secs(1);

    let mut frame_count = 0u32;
    let mut fps_mark = Instant::now();
    let mut running = true;

    // ---- 局域网自动发现 ----
    // 手机 IP 会变（换 WiFi、路由器重新分配），所以不做「问一次就记住」，
    // 而是没画面就自己扫一遍：只扫到一台就直接切过去，扫到多台才弹选择框。
    let (disc_tx, disc_rx) = mpsc::channel::<Vec<discover::Device>>();
    let mut scanning = false;
    let mut scan_round = 0u32;
    let mut last_scan_at: Option<Instant> = None;
    // 自动弹框每次启动只用一次，否则手机没开投屏时会一直被弹
    let mut auto_prompt_used = false;
    // Cmd+I：下次扫描结果一定要弹选择框（哪怕只扫到一台）
    let mut force_pick = false;
    let mut last_frame_at = Instant::now();

    if host.is_empty() {
        println!("没指定地址，先扫局域网找手机…");
    } else {
        println!("目标 {host}");
    }

    println!("底部导航：◁ 返回、○ 主页、□ 最近任务（Cmd+N 收起）；右上角开关 = 钉住/取消");
    println!("Cmd+P 钉住，Cmd+B 有框无框，Cmd+I 换设备，Cmd+左键拖窗");

    while running {
        // 扫描结果回来：决定连哪台
        if let Ok(devices) = disc_rx.try_recv() {
            scanning = false;
            let (cur, _) = target.current();
            let allow_dialog = force_pick || (vid_w == 0 && !auto_prompt_used);
            let new_host = if devices.is_empty() {
                // 一台都没扫到：给一次手填的机会（Cmd+I 时不受「只弹一次」限制）
                if allow_dialog {
                    auto_prompt_used = true;
                    let def = if cur.is_empty() { "192.168.1." } else { cur.as_str() };
                    ask_host(
                        def,
                        "局域网里没扫到手机。可以手动填手机 IP（手机 App 首页会显示 192.168.1.23:27184 这种）：",
                    )
                } else {
                    None
                }
            } else if devices.len() == 1 && !force_pick {
                let d = &devices[0];
                if d.ip == cur {
                    None
                } else {
                    println!("自动找到 {}", d.label());
                    Some(d.ip.clone())
                }
            } else if allow_dialog {
                auto_prompt_used = true;
                pick_device(&devices, &cur)
            } else {
                None
            };
            force_pick = false;

            if let Some(new) = new_host {
                if target.set(new.clone()) {
                    save_last_host(&new);
                    if let Ok(mut slot) = latest.lock() {
                        *slot = None;
                    }
                    // 换了设备，分辨率和比例都可能不同
                    texture = None;
                    vid_w = 0;
                    vid_h = 0;
                    window_sized = false;
                    // 纹理已经丢了，得画一帧黑的，不然窗口上还留着上一台手机的最后一帧
                    repaint = true;
                    println!("切换到 {new}");
                }
            }
        }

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
                        } else if key == Keycode::W && !cmd.is_empty() {
                            // 和点右上角的 × 一样
                            running = false;
                        } else if key == Keycode::M && !cmd.is_empty() {
                            canvas.window_mut().minimize();
                        } else if key == Keycode::P && !cmd.is_empty() {
                            // 「钉在桌面」= 窗口提到 NSFloatingWindowLevel，压在其他窗口上面
                            pinned = !pinned;
                            canvas.window_mut().set_always_on_top(pinned);
                            persist(&canvas, pinned, frameless);
                            repaint = true;
                        } else if key == Keycode::B && !cmd.is_empty() {
                            frameless = !frameless;
                            canvas.window_mut().set_bordered(!frameless);
                            persist(&canvas, pinned, frameless);
                            // 无边框和有边框的控件栏不一样，必须重画
                            repaint = true;
                        } else if key == Keycode::N && !cmd.is_empty() {
                            // 收起 / 展开底部导航栏。收起时顺手清掉高亮，
                            // 否则鼠标停在原位置、按钮却没了，会留下一个看不见的命中区
                            nav_visible = !nav_visible;
                            hot = ui::Hot::None;
                            repaint = true;
                        } else if key == Keycode::I && !cmd.is_empty() {
                            // 换设备：重新扫一遍局域网，扫到几台列几台，一台都没有再手填
                            force_pick = true;
                            last_scan_at = None;
                            if let Ok(mut s) = status.lock() {
                                *s = "重新搜索设备…".to_string();
                            }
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
                    let on_button = hot_at(&canvas, frameless, nav_visible, x, y);
                    // 无边框窗口没有标题栏，唯一的挪窗手段就是 Cmd + 左键拖
                    let gui = mod_state & (Mod::LGUIMOD | Mod::RGUIMOD);
                    if mouse_btn == MouseButton::Left && on_button != ui::Hot::None {
                        // 点按钮：只做按钮的事，不要把这一下当成手机上的点击
                        match on_button {
                            ui::Hot::Pin => {
                                pinned = !pinned;
                                canvas.window_mut().set_always_on_top(pinned);
                                persist(&canvas, pinned, frameless);
                                // 开关的样子变了，没有新帧也得重画一次
                                repaint = true;
                            }
                            ui::Hot::Min => canvas.window_mut().minimize(),
                            // 和 Cmd+Q 等价：循环退出后会把窗口位置写回配置
                            ui::Hot::Close => running = false,
                            // 底部导航键：直接发 GLOBAL_ACTION_*，不经过触摸注入
                            ui::Hot::Back => {
                                let _ = tx.send(protocol::simple_event(protocol::TYPE_BACK));
                            }
                            ui::Hot::Home => {
                                let _ = tx.send(protocol::simple_event(protocol::TYPE_HOME));
                            }
                            ui::Hot::Recents => {
                                let _ = tx.send(protocol::simple_event(protocol::TYPE_RECENTS));
                            }
                            ui::Hot::None => {}
                        }
                    } else if mouse_btn == MouseButton::Left && !gui.is_empty() {
                        let (wx, wy) = canvas.window().position();
                        win_drag = Some((x, y, wx, wy));
                    } else if nav_visible && ui::Nav::new(&canvas).in_band(x, y) {
                        // 打在导航条上但没命中按钮（按钮之间的缝）：条带不属于画面，
                        // 丢掉这一下，否则坐标会被 clamp 到画面底边，变成手机最底部的一次误触
                    } else {
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h, nav_visible).to_norm(x, y);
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
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h, nav_visible).to_norm(x, y);
                        let _ = tx.send(protocol::button_event(false, 0, nx, ny));
                    }
                }

                Event::MouseMotion { x, y, .. } => {
                    last_mouse = (x, y);
                    hot = hot_at(&canvas, frameless, nav_visible, x, y);
                    if let Some((mx0, my0, wx0, wy0)) = win_drag {
                        canvas.window_mut().set_position(
                            WindowPos::Positioned(wx0 + (x - mx0)),
                            WindowPos::Positioned(wy0 + (y - my0)),
                        );
                    } else if dragging {
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h, nav_visible).to_norm(x, y);
                        pending_move = Some((nx, ny));
                    }
                }

                Event::MouseWheel { y, .. } => {
                    // 只累加，真正发出去交给循环末尾按 70ms 合并一次
                    if y != 0 {
                        wheel_accum = (wheel_accum + y).clamp(-15, 15);
                    }
                }

                // 鼠标拖到窗口外松开时收不到 MouseButtonUp，
                // 不补这一下手机端会一直卡在「按下」状态，下一次点击才恢复
                Event::Window {
                    win_event: WindowEvent::Leave,
                    ..
                } => {
                    hot = ui::Hot::None;
                    if dragging {
                        dragging = false;
                        let (nx, ny) = current_viewport(&canvas, vid_w, vid_h, nav_visible)
                            .to_norm(last_mouse.0, last_mouse.1);
                        let _ = tx.send(protocol::button_event(false, 0, nx, ny));
                    }
                }

                // 被别的窗口盖住再露出来、改大小、从 Dock 还原：都要重画一帧，
                // 否则关掉 vsync 之后这块区域会一直是空白或旧画面
                Event::Window {
                    win_event:
                        WindowEvent::Exposed
                        | WindowEvent::Restored
                        | WindowEvent::Resized(..)
                        | WindowEvent::SizeChanged(..),
                    ..
                } => repaint = true,

                _ => {}
            }
        }

        // 鼠标移动每轮最多发一次，再加 8ms 的下限，避免把 control 通道灌满。
        // 到点了才 take，没到点就把最新坐标留着，下一轮接着用（不会丢掉最后那一点）
        if pending_move.is_some() && last_move_at.elapsed() >= Duration::from_millis(8) {
            if let Some((nx, ny)) = pending_move.take() {
                last_move_at = Instant::now();
                let _ = tx.send(protocol::move_event(nx, ny));
            }
        }

        // 滚轮合并：70ms 内的所有格数合成一条，条数塞进 dir（±1..±5）
        if wheel_accum != 0 && last_wheel_at.elapsed() >= Duration::from_millis(70) {
            let dir = wheel_accum.clamp(-5, 5) as i8;
            wheel_accum = 0;
            last_wheel_at = Instant::now();
            // 光标停在导航条上时不发：条带不属于画面，发了也是一次贴到底的滑动
            let on_nav = nav_visible && ui::Nav::new(&canvas).in_band(last_mouse.0, last_mouse.1);
            if !on_nav {
                let (nx, ny) = current_viewport(&canvas, vid_w, vid_h, nav_visible)
                    .to_norm(last_mouse.0, last_mouse.1);
                let _ = tx.send(protocol::scroll_event(dir, nx, ny));
            }
        }

        // 取最新一帧
        let mut got_frame = false;
        if let Ok(mut slot) = latest.lock() {
            if let Some(frame) = slot.take() {
                if texture.is_none() || frame.width != vid_w || frame.height != vid_h {
                    vid_w = frame.width;
                    vid_h = frame.height;
                    match creator.create_texture_streaming(PixelFormatEnum::IYUV, vid_w, vid_h) {
                        Ok(mut t) => {
                            // SDL 的纹理缩放默认是「最近邻」：窗口比视频小的时候，
                            // 它每 2 个像素里只取 1 个丢掉，细笔画和文字会断成一格一格。
                            // 手机 720×1600 投到 347×734 的窗口是 2.18 倍缩小，
                            // 最近邻下中文的横竖钩基本都会缺笔画，看着就是「画质差」。
                            // 改成线性采样，缩小时做加权平均，文字边缘才连续。
                            t.set_scale_mode(ScaleMode::Linear);
                            texture = Some(t);
                        }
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
                // 画面只占条带以上的区域，宽度要按这块高度换算，
                // 否则窗口会偏宽、画面两侧多出一截黑边
                let inset = if nav_visible { ui::NAV_BAR_H } else { 0 };
                let avail = wh.saturating_sub(inset).max(1);
                let scale = avail as f32 / vid_h as f32;
                let nw = (vid_w as f32 * scale).round() as u32;
                if (200..=2400).contains(&nw) {
                    let _ = canvas.window_mut().set_size(nw, wh);
                }
            }
        }

        // 有新帧、按钮高亮变了、或者窗口要求重画时才 present。
        // 关掉 vsync 之后既要省 CPU，也不能攒帧：新帧一到就立刻上屏。
        if got_frame || hot != last_hot || repaint {
            repaint = false;
            last_hot = hot;

            canvas.set_draw_color(Color::RGB(10, 12, 16));
            canvas.clear();

            if texture.is_some() && vid_w > 0 && vid_h > 0 {
                let vp = current_viewport(&canvas, vid_w, vid_h, nav_visible);
                if let Some(t) = &texture {
                    let _ = canvas.copy(t, None, Some(vp.to_rect()));
                }
            }

            // 右上角的一排控件画在视频之上，随时可点
            let bar = ui::Bar::new(&canvas, frameless);
            bar.draw(&mut canvas, pinned, hot);

            // 底部导航栏（返回 / 主页 / 最近任务）
            if nav_visible {
                let nav = ui::Nav::new(&canvas);
                nav.draw(&mut canvas, hot);
            }

            canvas.present();
        }

        if got_frame {
            frame_count += 1;
            last_frame_at = Instant::now();
        }

        let elapsed = fps_mark.elapsed();
        if elapsed >= Duration::from_secs(1) {
            let fps = frame_count as f32 / elapsed.as_secs_f32();
            let pin_tag = if pinned { " · 已钉住" } else { "" };
            let (cur_host, _) = target.current();
            let s = status.lock().map(|g| g.clone()).unwrap_or_default();
            // 解码耗时写成标题的一部分：几个 ms 说明客户端很轻松，
            // 画面慢半拍就是手机端编码或网络的事，不用在客户端找原因
            let cost_us = cost.load(Ordering::Relaxed);
            let cost_tag = if cost_us > 0 {
                format!(" · 解 {:.1}ms", cost_us as f32 / 1000.0)
            } else {
                String::new()
            };
            // 卡顿归因标签：只在真的发生过才显示，平时不占位置。
            // 「断流」= 帧根本没到（网络/手机不出帧）；
            // 「等IDR」= 帧到了但解不出（丢帧后等关键帧），两种原因的修法完全不同。
            let (stalls, max_gap, starves) = link.snapshot();
            let link_tag = if stalls > 0 || starves > 0 {
                let mut t = String::new();
                if stalls > 0 {
                    t.push_str(&format!(" · 断流{stalls}次/最长{max_gap}ms"));
                }
                if starves > 0 {
                    t.push_str(&format!(" · 等IDR{starves}次"));
                }
                t
            } else {
                String::new()
            };
            let title = if vid_w > 0 {
                // 有画面时也要把「断流/重连」写出来：fps 归零时窗口还停在最后一帧，
                // 不标出来根本分不清是程序卡死还是手机那边断了
                if fps < 0.5 {
                    format!("lan-mirror · {vid_w}×{vid_h} · 无信号（{s}）{pin_tag} · {cur_host}")
                } else {
                    format!(
                        "lan-mirror · {vid_w}×{vid_h} · {fps:.0} fps{cost_tag}{link_tag}{pin_tag} · {cur_host}"
                    )
                }
            } else {
                // 没有画面时把视频线程的状态摆在标题上：
                // 「连不上」和「收到了 SPS/PPS 但解不出」是两类完全不同的问题
                format!("lan-mirror · {s}{pin_tag} · {cur_host} · Cmd+I 换设备")
            };
            let _ = canvas.window_mut().set_title(&title);
            frame_count = 0;
            fps_mark = Instant::now();
        }

        // ---- 什么时候扫一遍局域网 ----
        // 没地址、或者连续 3 秒没画面就扫；前三次 8 秒一轮，之后放缓到 30 秒，
        // 免得手机一直没开投屏时还在持续空扫。
        let now = Instant::now();
        let silent = now.duration_since(last_frame_at);
        let cooldown = if scan_round < 3 {
            Duration::from_secs(8)
        } else {
            Duration::from_secs(30)
        };
        let cool = last_scan_at.map_or(true, |t| now.duration_since(t) >= cooldown);
        let no_host = target.current().0.is_empty();
        if !scanning && cool && (no_host || silent > Duration::from_secs(3)) {
            scanning = true;
            scan_round += 1;
            last_scan_at = Some(now);
            let seed = target.current().0;
            let tx = disc_tx.clone();
            std::thread::spawn(move || {
                let _ = tx.send(discover::scan(&seed));
            });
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
    host: Option<String>,
    pin: bool,
    frameless: bool,
    no_pin: bool,
    no_frameless: bool,
    scan: bool,
    vsync: bool,
}

fn print_usage() {
    eprintln!("用法: lan-mirror-desktop [手机IP] [选项]");
    eprintln!();
    eprintln!("不写手机 IP 时用上次连过的地址；连不上会自动扫局域网找手机，");
    eprintln!("手机换了 IP 也能自己跟上，不需要手动改。Cmd+I 可以立刻重扫。");
    eprintln!();
    eprintln!("选项:");
    eprintln!("  -p, --pin          启动即钉住（窗口置顶）");
    eprintln!("  -f, --frameless    无边框，配合 --pin 当桌面小窗用");
    eprintln!("      --no-pin       忽略上次记住的状态，强制不置顶");
    eprintln!("      --no-frameless 忽略上次记住的状态，强制带边框");
    eprintln!("      --scan         只扫一遍局域网，打印找到的手机就退出");
    eprintln!("      --vsync        开垂直同步（默认关：开着一帧最多要等 16ms 才上屏）");
    eprintln!("  -h, --help         显示本帮助");
    eprintln!();
    eprintln!("窗口内操作:");
    eprintln!("  右上角             无边框时：× 退出、— 最小化、开关 = 钉住/取消（状态会记住）");
    eprintln!("                     带边框时只有钉住开关，最小化/关闭用系统红绿灯");
    eprintln!("  底部导航栏         ◁ 返回、○ 主页、□ 最近任务（点一下就发，不传成触摸）");
    eprintln!("  Cmd+P / Cmd+B       钉住 / 有框无框");
    eprintln!("  Cmd+N              收起 / 展开底部导航栏（不想它挡住画面时）");
    eprintln!("  Cmd+I              换设备（重扫局域网）");
    eprintln!("  Cmd+M / Cmd+W       最小化 / 退出");
    eprintln!("  Esc / Home / Cmd+Tab  返回 / 主页 / 最近任务（和导航栏等效）");
    eprintln!("  右键 / 中键         返回 / 主页");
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
    let mut scan = false;
    let mut vsync = false;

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
            "--scan" => scan = true,
            "--vsync" => vsync = true,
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
        // 双击启动走这里：不当作错误，交给后面的自动发现/弹框
        return Options {
            host: None,
            pin,
            frameless,
            no_pin,
            no_frameless,
            scan,
            vsync,
        };
    };

    Options {
        host: Some(normalize_host(&host)),
        pin,
        frameless,
        no_pin,
        no_frameless,
        scan,
        vsync,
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

/// 放 Application Support 而不是项目目录：这是运行期状态，不该进仓库。
/// 从访达双击 .app 启动时工作目录是 `/`，所以任何配置都不能用相对路径。
fn app_dir() -> Option<PathBuf> {
    let home = std::env::var_os("HOME")?;
    Some(
        PathBuf::from(home)
            .join("Library")
            .join("Application Support")
            .join("lan-mirror"),
    )
}

fn state_path() -> Option<PathBuf> {
    Some(app_dir()?.join("window.txt"))
}

fn host_path() -> Option<PathBuf> {
    Some(app_dir()?.join("host.txt"))
}

/// 上次连过的手机地址，双击启动时直接用
fn load_last_host() -> Option<String> {
    let text = fs::read_to_string(host_path()?).ok()?;
    let host = normalize_host(&text);
    if host.is_empty() {
        None
    } else {
        Some(host)
    }
}

fn save_last_host(host: &str) {
    let Some(path) = host_path() else { return };
    if let Some(dir) = path.parent() {
        let _ = fs::create_dir_all(dir);
    }
    let _ = fs::write(path, format!("{host}\n"));
}

/// 把用户输入整理成裸 `ip`：
/// 允许直接粘 App 上的 `192.168.1.23:27184`，也容忍 `ws://` 和结尾斜杠
fn normalize_host(raw: &str) -> String {
    let mut s = raw.trim().to_string();
    for prefix in ["ws://", "wss://", "http://", "https://"] {
        if let Some(rest) = s.strip_prefix(prefix) {
            s = rest.to_string();
            break;
        }
    }
    let mut s = s.trim().trim_end_matches('/').to_string();
    if let Some(rest) = s.strip_suffix(":27184") {
        s = rest.to_string();
    }
    s
}

/// 用系统弹框问 IP。扫不到设备、或者用户主动要手填时用，省得为了填个地址去开终端。
/// osascript 的 display dialog 不需要任何额外权限；用户点取消则返回 None。
fn ask_host(default: &str, prompt: &str) -> Option<String> {
    let default = default.replace(['"', '\\'], "");
    let prompt = prompt.replace(['"', '\\'], "");
    let script = format!(
        r#"display dialog "{prompt}" default answer "{default}" with title "lan-mirror 投屏" buttons {{"取消", "连接"}} default button "连接""#
    );
    let out = std::process::Command::new("/usr/bin/osascript")
        .arg("-e")
        .arg(&script)
        .output()
        .ok()?;
    // 点取消时 osascript 退出码是 1，stdout 为空
    if !out.status.success() {
        return None;
    }
    let text = String::from_utf8_lossy(&out.stdout);
    // 输出形如：button returned:连接, text returned:192.168.1.23
    // 被系统自动收起时会多一段 ", gave up:true"，所以按逗号切段取，别整串当 IP
    let host = normalize_host(
        text.split(", ")
            .find_map(|seg| seg.strip_prefix("text returned:"))
            .unwrap_or(""),
    );
    if host.is_empty() {
        None
    } else {
        Some(host)
    }
}

/// 列出扫到的手机让用户挑，顺带提供「手动输入」。
/// 用 choose from list 而不是自己画列表：不引 UI 库，也不占 SDL 的渲染线程。
fn pick_device(devices: &[discover::Device], current: &str) -> Option<String> {
    const MANUAL: &str = "手动输入 IP…";
    if devices.is_empty() {
        return ask_host(
            if current.is_empty() { "192.168.1." } else { current },
            "请输入手机 IP（手机 App 首页会显示 192.168.1.23:27184 这种）：",
        );
    }

    // AppleScript 的列表用逗号分隔，元素里的逗号和引号会截断，先替掉
    let esc = |s: &str| s.replace(['"', '\\'], "").replace(',', "，");
    let labels: Vec<String> = devices.iter().map(|d| d.label()).collect();
    let mut items: Vec<String> = labels.iter().map(|s| format!("\"{}\"", esc(s))).collect();
    items.push(format!("\"{MANUAL}\""));

    // 默认选中当前这台，回车就是「继续用它」
    let default = devices
        .iter()
        .position(|d| d.ip == current)
        .map(|i| labels[i].clone())
        .unwrap_or_else(|| labels[0].clone());

    let script = format!(
        r#"set r to choose from list {{{}}} with title "lan-mirror 选择设备" with prompt "局域网里找到 {} 台手机：" default items {{"{}"}} OK button name "连接" cancel button name "取消"
if r is false then
	return ""
end if
return item 1 of r"#,
        items.join(", "),
        devices.len(),
        esc(&default)
    );

    let out = std::process::Command::new("/usr/bin/osascript")
        .arg("-e")
        .arg(&script)
        .output()
        .ok()?;
    if !out.status.success() {
        return None;
    }
    let picked = String::from_utf8_lossy(&out.stdout).trim().to_string();
    if picked.is_empty() {
        return None;
    }
    if picked.starts_with("手动输入") {
        return ask_host(
            if current.is_empty() { "192.168.1." } else { current },
            "请输入手机 IP（手机 App 首页会显示 192.168.1.23:27184 这种）：",
        );
    }
    // 每行都是「IP · 设备名 · 分辨率」，行首就是 IP
    let ip = picked.split_whitespace().next()?.to_string();
    if ip.is_empty() {
        None
    } else {
        Some(ip)
    }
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

/// nav_visible 时视频区要让开底部的导航条——条带是占位的，
/// 不让开的话画面最下面一行会被盖住（微信 tab 栏那种）。
fn current_viewport(
    canvas: &Canvas<Window>,
    vid_w: u32,
    vid_h: u32,
    nav_visible: bool,
) -> Viewport {
    let (ww, wh) = canvas.output_size().unwrap_or((INIT_W, INIT_H));
    let inset = if nav_visible { ui::NAV_BAR_H } else { 0 };
    Viewport::compute(ww, wh, vid_w, vid_h, inset)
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
    /// bottom_inset：窗口底部要留给别的控件的像素高度（导航条），视频只在剩余区域里居中
    fn compute(win_w: u32, win_h: u32, vid_w: u32, vid_h: u32, bottom_inset: u32) -> Self {
        let avail_h = win_h.saturating_sub(bottom_inset);
        if vid_w == 0 || vid_h == 0 {
            return Self {
                dx: 0.0,
                dy: 0.0,
                dw: win_w as f32,
                dh: avail_h as f32,
            };
        }
        let scale = (win_w as f32 / vid_w as f32).min(avail_h as f32 / vid_h as f32);
        let dw = vid_w as f32 * scale;
        let dh = vid_h as f32 * scale;
        Self {
            dx: (win_w as f32 - dw) / 2.0,
            dy: (avail_h as f32 - dh) / 2.0,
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
