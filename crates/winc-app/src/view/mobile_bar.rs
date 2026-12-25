//! Android 移动端编辑快捷工具条的绘制。

use super::*;
use crate::app::{MOBILE_ACTIONS, MobileAction};

/// 按钮文字两侧的内边距（逻辑像素）。
const BTN_PAD_X: f32 = 9.0;
/// 单个按钮的最小宽度（逻辑像素），保证方向键等单字符按钮易于触控。
const BTN_MIN_W: f32 = 34.0;
/// 相邻按钮之间的间距（逻辑像素）。
const BTN_GAP: f32 = 6.0;
/// 两端内容可继续滚动时的渐隐宽度（逻辑像素）。
const FADE_W: f32 = 20.0;

/// 绘制移动端编辑快捷工具条，并记录本帧各按钮的命中区域。
pub(super) fn draw_mobile_bar(app: &mut App, frame: &mut Frame<'_>) {
    let bar = app.layout.mobile_bar;
    if bar.w <= 0.0 || bar.h <= 0.0 {
        return;
    }
    let palette = std::sync::Arc::clone(&app.palette);
    let p = &*palette;
    frame.surface(bar, p.frame_bg);

    let view = Rect::new(
        bar.x + ISLAND_MARGIN,
        bar.y,
        (bar.w - ISLAND_MARGIN * 2.0).max(0.0),
        bar.h,
    );
    if view.w <= 0.0 {
        return;
    }

    let font = Font::ui(app.fonts.ui_small);
    let mut widths = [0.0f32; MOBILE_ACTIONS.len()];
    let mut total = 0.0f32;
    for (i, &action) in MOBILE_ACTIONS.iter().enumerate() {
        let tw = frame.measure(font, action.label());
        let w = (tw + BTN_PAD_X * 2.0).max(BTN_MIN_W).ceil();
        widths[i] = w;
        if i > 0 {
            total += BTN_GAP;
        }
        total += w;
    }

    let max_scroll = (total - view.w).max(0.0);
    app.mobile_bar.max_scroll = max_scroll;
    app.mobile_bar.scroll = app.mobile_bar.scroll.clamp(0.0, max_scroll);
    let scroll = drawn_scroll(app.mobile_bar.scroll);

    let dirty = app.editor.active().is_some_and(|doc| doc.is_dirty());
    let btn_y = bar.y + 5.0;
    let btn_h = (bar.h - 8.0).max(0.0);
    let mut hits = Vec::with_capacity(MOBILE_ACTIONS.len());

    frame.within(view, |frame| {
        let mut x = view.x - scroll;
        for (&action, &w) in MOBILE_ACTIONS.iter().zip(&widths) {
            let pill = Rect::new(x.round(), btn_y, w, btn_h);
            x += w + BTN_GAP;
            if pill.right() < view.x || pill.x > view.right() {
                continue;
            }
            let hovered = app.pointer.hover == Hover::MobileBar(action);
            let highlight = action == MobileAction::Save && dirty;
            let fill = if highlight {
                p.accent.alpha(if hovered { 0.28 } else { 0.18 })
            } else if hovered {
                p.hover
            } else {
                p.group_bg
            };
            frame.rect_clipped(pill, RADIUS_ROW, fill, view);
            let color = if highlight {
                p.accent
            } else if action == MobileAction::Save {
                p.text_muted
            } else {
                p.text
            };
            let label = action.label();
            let tw = frame.measure(font, label);
            let tx = (pill.x + (pill.w - tw) / 2.0).round();
            let clip = pill.intersect(view);
            ui_text_small(frame, app, tx, pill, label, color, clip);
            if clip.w > 0.0 && clip.h > 0.0 {
                hits.push((clip, action));
            }
        }
    });
    app.hits.mobile_bar = hits;

    let fade_y = bar.y + 4.0;
    let fade_h = (bar.h - 6.0).max(0.0);
    let left_alpha = (scroll / FADE_W).min(1.0);
    if left_alpha > 0.0 {
        let left = Rect::new(view.x, fade_y, FADE_W.min(view.w), fade_h);
        frame.with_opacity(left_alpha, |frame| fade(app, frame, left, p.frame_bg, true));
    }
    let right_alpha = ((max_scroll - scroll) / FADE_W).min(1.0);
    if right_alpha > 0.0 {
        let w = FADE_W.min(view.w);
        let right = Rect::new(view.right() - w, fade_y, w, fade_h);
        frame.with_opacity(right_alpha, |frame| {
            fade(app, frame, right, p.frame_bg, false)
        });
    }
}
