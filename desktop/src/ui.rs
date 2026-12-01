//! 窗口上浮着的两组控件：
//!   - 右上角一排小开关（钉住 / 最小化 / 关闭）
//!   - 底部一条导航栏（返回 / 主页 / 最近任务）
//!
//! 本机装不上 SDL2_ttf（Homebrew 的 sandbox 在这个环境里跑不起来），
//! 所以不画文字，图标全部用矩形和圆拼出来：
//!   [图钉+拨动开关]  钉住 / 取消钉住
//!   [—]             最小化（仅无边框时）
//!   [×]             关闭（仅无边框时）
//!   [◁] [○] [□]     返回 / 主页 / 最近任务
//!
//! 为什么只在无边框时画 —/×：带边框的窗口本来就有系统红绿灯，
//! 再叠一层既重复又挡住手机画面；而无边框窗口没有红绿灯，
//! 不给这两个按钮，用户想最小化或退出就只剩快捷键一条路。
//!
//! 为什么要那三个导航键：手机若是手势导航，画面里就没有可见的返回键，
//! 用鼠标去模拟「侧滑返回 / 上滑回桌面」既别扭又容易误触成滑动；
//! 直接发 GLOBAL_ACTION_* 一个点击到位。Cmd+N 可以整体收起这条栏，
//! 免得挡住画面最底下那一行内容。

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
    // ---- 底部导航栏 ----
    Back,
    Home,
    Recents,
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

// ===================== 底部导航栏 =====================

pub const NAV_BTN_W: u32 = 56;
pub const NAV_BTN_H: u32 = 34;
const NAV_GAP: i32 = 8;
/// 按钮上下的留白
const NAV_PAD: i32 = 10;
/// 导航条整体高度。视频区要按它扣掉这么多——条带占的是窗口底部，
/// 不压在画面上，所以点手机界面最底下那行（微信的 tab、键盘最后一行）不会被挡。
pub const NAV_BAR_H: u32 = NAV_BTN_H + (NAV_PAD as u32) * 2;

/// 底部居中的三颗导航键，顺序按 Android 传统：返回 / 主页 / 最近任务。
pub struct Nav {
    /// 条带本身（整宽 × NAV_BAR_H），先铺不透明底色再画按钮
    band: Rect,
    back: Rect,
    home: Rect,
    recents: Rect,
}

impl Nav {
    pub fn new(canvas: &Canvas<Window>) -> Self {
        let (w, h) = canvas.output_size().unwrap_or((480, 854));
        let bw = NAV_BTN_W as i32;
        let total = bw * 3 + NAV_GAP * 2;
        // 窗口比三颗按钮还窄时贴左边，别让第一颗跑到窗口外
        let left = ((w as i32 - total) / 2).max(MARGIN);

        // 条带贴着窗口底边；窗口矮到放不下条带时就只剩条带
        let band_top = (h as i32 - NAV_BAR_H as i32).max(0);
        let band_h = NAV_BAR_H.min(h);
        let top = band_top + ((band_h as i32 - NAV_BTN_H as i32) / 2).max(0);

        Self {
            band: Rect::new(0, band_top, w, band_h),
            back: Rect::new(left, top, NAV_BTN_W, NAV_BTN_H),
            home: Rect::new(left + bw + NAV_GAP, top, NAV_BTN_W, NAV_BTN_H),
            recents: Rect::new(left + (bw + NAV_GAP) * 2, top, NAV_BTN_W, NAV_BTN_H),
        }
    }

    /// 这一下落在导航条上（含按钮之间的空白）。
    /// 条带区域不属于视频，命中这里就不该翻译成手机上的触摸。
    pub fn in_band(&self, x: i32, y: i32) -> bool {
        hit(self.band, x, y)
    }

    pub fn hot(&self, x: i32, y: i32) -> Hot {
        if hit(self.back, x, y) {
            Hot::Back
        } else if hit(self.home, x, y) {
            Hot::Home
        } else if hit(self.recents, x, y) {
            Hot::Recents
        } else {
            Hot::None
        }
    }

    pub fn draw(&self, canvas: &mut Canvas<Window>, hot: Hot) {
        // 条带不透明、铺满整宽：它占的是视频之外的区域，不是压在画面上的浮层。
        // 底色用窗口背景色，视觉上就是窗口底部多了一条操作区。
        let _ = canvas.set_blend_mode(BlendMode::NONE);
        canvas.set_draw_color(Color::RGB(10, 12, 16));
        let _ = canvas.fill_rect(self.band);
        // 顶端 1px 亮线，把「画面区 / 操作区」的边界交代清楚
        canvas.set_draw_color(Color::RGB(36, 42, 54));
        let _ = canvas.fill_rect(Rect::new(self.band.x(), self.band.y(), self.band.width(), 1));

        draw_back(canvas, self.back, hot == Hot::Back);
        draw_home(canvas, self.home, hot == Hot::Home);
        draw_recents(canvas, self.recents, hot == Hot::Recents);
    }
}

/// ◁ 尖端朝左的实心三角，用逐行横线填（SDL 没有多边形接口）
fn draw_back(canvas: &mut Canvas<Window>, rect: Rect, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);
    capsule(canvas, rect, plate(hover));
    let cx = rect.x() + rect.width() as i32 / 2;
    let cy = rect.y() + rect.height() as i32 / 2;
    canvas.set_draw_color(icon(hover));
    // 高 13 行（dy -6..=6），中间那行最长 11px，上下两端收到 2px
    for dy in -6..=6i32 {
        let rows = 11 - dy.abs() * 11 / 7;
        let _ = canvas.fill_rect(Rect::new(cx - 4, cy + dy, rows as u32, 1));
    }
}

/// ○ 实心圆
fn draw_home(canvas: &mut Canvas<Window>, rect: Rect, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);
    capsule(canvas, rect, plate(hover));
    let cx = rect.x() + rect.width() as i32 / 2;
    let cy = rect.y() + rect.height() as i32 / 2;
    circle(canvas, cx, cy, 6, icon(hover));
}

/// □ 空心方框（2px 线，13×13）
fn draw_recents(canvas: &mut Canvas<Window>, rect: Rect, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);
    capsule(canvas, rect, plate(hover));
    let cx = rect.x() + rect.width() as i32 / 2;
    let cy = rect.y() + rect.height() as i32 / 2;
    canvas.set_draw_color(icon(hover));
    let s = 6i32;
    let t = 2i32;
    let side = (s * 2 + 1) as u32;
    let _ = canvas.fill_rect(Rect::new(cx - s, cy - s, side, t as u32));
    let _ = canvas.fill_rect(Rect::new(cx - s, cy + s - t + 1, side, t as u32));
    let _ = canvas.fill_rect(Rect::new(cx - s, cy - s, t as u32, side));
    let _ = canvas.fill_rect(Rect::new(cx + s - t + 1, cy - s, t as u32, side));
}
