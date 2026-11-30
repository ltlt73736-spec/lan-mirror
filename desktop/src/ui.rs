//! 窗口内的小控件：右上角的「钉住」开关。
//!
//! 本机装不上 SDL2_ttf（Homebrew 的 sandbox 在这个环境里跑不起来），
//! 所以不画文字，图标全部用矩形和圆拼出来：
//!   左边一个图钉，右边一个拨动开关，蓝色=已钉住，灰色=未钉住。
//! 这样不用任何字体、不用额外依赖，改完就能编译。

use sdl2::pixels::Color;
use sdl2::rect::{Point, Rect};
use sdl2::render::{BlendMode, Canvas};
use sdl2::video::Window;

pub const BTN_W: u32 = 78;
pub const BTN_H: u32 = 30;
const MARGIN: i32 = 8;

/// 按钮在窗口里的位置：右上角，留 8px 边距
pub fn pin_button(canvas: &Canvas<Window>) -> Rect {
    let (w, _) = canvas.output_size().unwrap_or((480, 854));
    Rect::new(
        (w as i32 - BTN_W as i32 - MARGIN).max(0),
        MARGIN,
        BTN_W,
        BTN_H,
    )
}

pub fn hit(rect: Rect, x: i32, y: i32) -> bool {
    rect.contains_point(Point::new(x, y))
}

/// pinned 决定开关状态，hover 只影响底板亮度
pub fn draw_pin_button(canvas: &mut Canvas<Window>, rect: Rect, pinned: bool, hover: bool) {
    let _ = canvas.set_blend_mode(BlendMode::BLEND);

    // 底板：半透明胶囊，压在视频上也能看清，但不会完全挡住内容
    let plate = if hover {
        Color::RGBA(46, 56, 74, 240)
    } else {
        Color::RGBA(14, 18, 26, 205)
    };
    capsule(canvas, rect, plate);

    // 左半：图钉图标（头 + 颈 + 针）
    let gx = rect.x() + 12;
    let gy = rect.y() + 7;
    let icon = if pinned {
        Color::RGB(255, 255, 255)
    } else {
        Color::RGB(168, 178, 194)
    };
    canvas.set_draw_color(icon);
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
    circle(canvas, knob_x, track.y() + track.height() as i32 / 2, knob_r, knob_color);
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
