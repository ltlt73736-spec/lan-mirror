//! 窗口右上角的那一排小控件。
//!
//! 本机装不上 SDL2_ttf（Homebrew 的 sandbox 在这个环境里跑不起来），
//! 所以不画文字，图标全部用矩形和圆拼出来：
//!   [图钉+拨动开关]  钉住 / 取消钉住
//!   [—]             最小化（仅无边框时）
//!   [×]             关闭（仅无边框时）
//!
//! 为什么只在无边框时画 —/×：带边框的窗口本来就有系统红绿灯，
//! 再叠一层既重复又挡住手机画面；而无边框窗口没有红绿灯，
//! 不给这两个按钮，用户想最小化或退出就只剩快捷键一条路。

use sdl2::pixels::Color;
use sdl2::rect::{Point, Rect};
use sdl2::render::{BlendMode, Canvas};
use sdl2::video::Window;

pub const BTN_W: u32 = 78;
pub const BTN_H: u32 = 30;
/// 方形控制按钮（最小化 / 关闭）的边长
const CTRL_W: u32 = 34;
const MARGIN: i32 = 8;
/// 按钮之间的缝
const GAP: i32 = 6;

/// 鼠标压在哪一块上
#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Hot {
    None,
    Pin,
    Min,
    Close,
}

/// 右上角控件栏的位置。从右往左排：关闭、最小化、钉住开关。
pub struct Bar {
    pin: Rect,
    min: Option<Rect>,
    close: Option<Rect>,
}

impl Bar {
    /// frameless 决定要不要多给两个窗口按钮；
    /// 位置每帧重算，所以运行中 Cmd+B 切边框也能立刻跟上。
    pub fn new(canvas: &Canvas<Window>, frameless: bool) -> Self {
        let (w, _) = canvas.output_size().unwrap_or((480, 854));
        let mut right = w as i32 - MARGIN;
        let mut min = None;
        let mut close = None;

        if frameless {
            let c = Rect::new(right - CTRL_W as i32, MARGIN, CTRL_W, BTN_H);
            right = c.x() - GAP;
            let m = Rect::new(right - CTRL_W as i32, MARGIN, CTRL_W, BTN_H);
            right = m.x() - GAP;
            min = Some(m);
            close = Some(c);
        }

        Self {
            pin: Rect::new((right - BTN_W as i32).max(0), MARGIN, BTN_W, BTN_H),
            min,
            close,
        }
    }

    pub fn hot(&self, x: i32, y: i32) -> Hot {
        if hit(self.pin, x, y) {
            Hot::Pin
        } else if self.min.map_or(false, |r| hit(r, x, y)) {
            Hot::Min
        } else if self.close.map_or(false, |r| hit(r, x, y)) {
            Hot::Close
        } else {
            Hot::None
        }
    }

    pub fn draw(&self, canvas: &mut Canvas<Window>, pinned: bool, hot: Hot) {
        if let Some(r) = self.min {
            draw_min(canvas, r, hot == Hot::Min);
        }
        if let Some(r) = self.close {
            draw_close(canvas, r, hot == Hot::Close);
        }
        draw_pin_button(canvas, self.pin, pinned, hot == Hot::Pin);
    }
}

pub fn hit(rect: Rect, x: i32, y: i32) -> bool {
    rect.contains_point(Point::new(x, y))
}

fn plate(hover: bool) -> Color {
    if hover {
        Color::RGBA(46, 56, 74, 240)
    } else {
        Color::RGBA(14, 18, 26, 205)
    }
}

fn icon(hover: bool) -> Color {
    if hover {
        Color::RGB(255, 255, 255)
    } else {
        Color::RGB(168, 178, 194)
    }
}

/// pinned 决定开关状态，hover 只影响底板亮度
pub fn draw_pin_button(canvas: &mut Canvas<Window>, rect: Rect, pinned: bool, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);

    // 底板：半透明胶囊，压在视频上也能看清，但不会完全挡住内容
    capsule(canvas, rect, plate(hover));

    // 左半：图钉图标（头 + 颈 + 针）
    let gx = rect.x() + 12;
    let gy = rect.y() + 7;
    let tint = if pinned {
        Color::RGB(255, 255, 255)
    } else {
        icon(hover)
    };
    canvas.set_draw_color(tint);
    let _ = canvas.fill_rect(Rect::new(gx, gy, 12, 3)); // 钉帽
    let _ = canvas.fill_rect(Rect::new(gx + 3, gy + 3, 6, 6)); // 钉身
    let _ = canvas.fill_rect(Rect::new(gx + 5, gy + 9, 2, 5)); // 钉针

    // 右半：拨动开关
    let track = Rect::new(rect.x() + rect.width() as i32 - 46, rect.y() + 7, 36, 16);
    let track_color = if pinned {
        Color::RGB(56, 132, 255)
    } else {
        Color::RGB(88, 96, 112)
    };
    capsule(canvas, track, track_color);

    // 滑块：半径 6，开启时靠右
    let knob_r = 6;
    let knob_x = if pinned {
        track.x() + track.width() as i32 - knob_r - 2
    } else {
        track.x() + knob_r + 2
    };
    let knob_color = if pinned {
        Color::RGB(255, 255, 255)
    } else {
        Color::RGB(206, 212, 222)
    };
    circle(
        canvas,
        knob_x,
        track.y() + track.height() as i32 / 2,
        knob_r,
        knob_color,
    );
}

fn draw_min(canvas: &mut Canvas<Window>, rect: Rect, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);
    capsule(canvas, rect, plate(hover));
    let cx = rect.x() + rect.width() as i32 / 2;
    let cy = rect.y() + rect.height() as i32 / 2;
    canvas.set_draw_color(icon(hover));
    let _ = canvas.fill_rect(Rect::new(cx - 5, cy, 11, 2));
}

fn draw_close(canvas: &mut Canvas<Window>, rect: Rect, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);
    // 悬停时整块变红：这是唯一不可逆的按钮，得让人一眼看清点的是它
    let bg = if hover {
        Color::RGBA(214, 62, 62, 245)
    } else {
        plate(false)
    };
    capsule(canvas, rect, bg);

    let cx = rect.x() + rect.width() as i32 / 2;
    let cy = rect.y() + rect.height() as i32 / 2;
    canvas.set_draw_color(if hover {
        Color::RGB(255, 255, 255)
    } else {
        icon(false)
    });
    // 两条对角线拼叉；SDL 的 draw_line 只有 1px，用 2x2 的小块叠出粗细
    for d in -5..=4 {
        let _ = canvas.fill_rect(Rect::new(cx + d, cy + d, 2, 2));
        let _ = canvas.fill_rect(Rect::new(cx + d, cy - d, 2, 2));
    }
}

/// 胶囊 = 中间矩形 + 两端半圆
fn capsule(canvas: &mut Canvas<Window>, rect: Rect, color: Color) {
    let r = rect.height() as i32 / 2;
    if rect.width() as i32 <= 2 * r {
        circle(
            canvas,
            rect.x() + rect.width() as i32 / 2,
            rect.y() + r,
            r,
            color,
        );
        return;
    }
    canvas.set_draw_color(color);
    let _ = canvas.fill_rect(Rect::new(
        rect.x() + r,
        rect.y(),
        rect.width() - 2 * r as u32,
        rect.height(),
    ));
    circle(canvas, rect.x() + r, rect.y() + r, r, color);
    circle(
        canvas,
        rect.x() + rect.width() as i32 - r,
        rect.y() + r,
        r,
        color,
    );
}

/// SDL2 的 renderer 没有画圆接口，用逐行横线填一个实心圆
fn circle(canvas: &mut Canvas<Window>, cx: i32, cy: i32, r: i32, color: Color) {
    canvas.set_draw_color(color);
    for dy in -r..=r {
        let dx = (((r * r - dy * dy) as f64).sqrt()) as i32;
        let _ = canvas.draw_line(Point::new(cx - dx, cy + dy), Point::new(cx + dx, cy + dy));
    }
}
