//! Android 移动端编辑快捷工具条：无实体键盘时的触控常用操作与导航键。
//!
//! 打开文档时常驻状态栏正上方，单行可横向滑动；点击按钮执行对应动作或合成命名键，不抢走
//! 编辑区焦点、也不强制弹出或收起软键盘。

use winc_keymap::Action;
use winit::keyboard::NamedKey;

use super::*;

/// 移动端快捷工具条的高度（逻辑像素）。
pub const MOBILE_BAR_HEIGHT: f32 = 34.0;

/// 快捷工具条中的按钮动作。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MobileAction {
    /// 保存当前文档。
    Save,
    /// 撤销。
    Undo,
    /// 重做。
    Redo,
    /// 打开页内查找条。
    Find,
    /// 打开命令面板。
    Commands,
    /// 输入 Tab 键。
    Tab,
    /// 输入 Escape 键。
    Escape,
    /// 光标左移。
    Left,
    /// 光标下移。
    Down,
    /// 光标上移。
    Up,
    /// 光标右移。
    Right,
    /// 光标移至行首。
    Home,
    /// 光标移至行尾。
    End,
    /// 全选。
    SelectAll,
    /// 复制。
    Copy,
    /// 粘贴。
    Paste,
}

/// 快捷工具条中按顺序排列的全部按钮：首屏放高频操作，右滑接方向键与剪贴板。
pub const MOBILE_ACTIONS: [MobileAction; 16] = [
    MobileAction::Save,
    MobileAction::Undo,
    MobileAction::Redo,
    MobileAction::Find,
    MobileAction::Commands,
    MobileAction::Tab,
    MobileAction::Escape,
    MobileAction::Left,
    MobileAction::Down,
    MobileAction::Up,
    MobileAction::Right,
    MobileAction::Home,
    MobileAction::End,
    MobileAction::SelectAll,
    MobileAction::Copy,
    MobileAction::Paste,
];

impl MobileAction {
    /// 按钮上显示的简短文字。
    pub fn label(self) -> &'static str {
        match self {
            MobileAction::Save => "保存",
            MobileAction::Undo => "撤销",
            MobileAction::Redo => "重做",
            MobileAction::Find => "查找",
            MobileAction::Commands => "命令",
            MobileAction::Tab => "Tab",
            MobileAction::Escape => "Esc",
            MobileAction::Left => "←",
            MobileAction::Down => "↓",
            MobileAction::Up => "↑",
            MobileAction::Right => "→",
            MobileAction::Home => "Home",
            MobileAction::End => "End",
            MobileAction::SelectAll => "全选",
            MobileAction::Copy => "复制",
            MobileAction::Paste => "粘贴",
        }
    }
}

/// 移动端快捷工具条的横向滚动状态。
#[derive(Default)]
pub struct MobileBarState {
    /// 当前横向滚动偏移（逻辑像素）。
    pub scroll: f32,
    /// 最大横向滚动偏移（逻辑像素），由绘制阶段按按钮总宽更新。
    pub max_scroll: f32,
}

impl App {
    /// 返回当前帧移动端快捷工具条应占用的高度（逻辑像素）；仅在 Android 打开文档且编辑区
    /// 高度充足时显示，开始页、设置窗口及横屏键盘极端挤压时自动隐藏。
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub(in crate::app) fn mobile_bar_height(&self, safe_h: f32, status_height: f32) -> f32 {
        if !cfg!(target_os = "android")
            || self.is_settings_window()
            || self.editor.active().is_none()
        {
            return 0.0;
        }
        // 横屏软键盘弹起后若剩余内容区不足 120 逻辑像素，则优先把高度让给代码编辑区。
        if safe_h - TOP_BAR_END - status_height < 120.0 {
            return 0.0;
        }
        MOBILE_BAR_HEIGHT
    }

    /// 窗口坐标 `(x, y)` 是否落在移动端快捷工具条区域内。
    #[cfg_attr(not(target_os = "android"), allow(dead_code))]
    pub(in crate::app) fn on_mobile_bar_at(&self, x: f32, y: f32) -> bool {
        self.layout.mobile_bar.h > 0.0 && self.layout.mobile_bar.contains(x, y)
    }

    /// 执行移动端快捷工具条上的按钮动作。
    pub(in crate::app) fn run_mobile_action(&mut self, action: MobileAction) {
        match action {
            MobileAction::Save => {
                self.run_action(Action::Save);
            }
            MobileAction::Undo => {
                self.run_action(Action::Undo);
            }
            MobileAction::Redo => {
                self.run_action(Action::Redo);
            }
            MobileAction::Find => {
                self.run_action(Action::Find);
            }
            MobileAction::Commands => {
                self.run_action(Action::ShowCommands);
            }
            MobileAction::SelectAll => {
                self.run_action(Action::SelectAll);
            }
            MobileAction::Copy => {
                self.run_action(Action::Copy);
            }
            MobileAction::Paste => {
                self.run_action(Action::Paste);
            }
            MobileAction::Tab => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::Tab));
            }
            MobileAction::Escape => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::Escape));
            }
            MobileAction::Left => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::ArrowLeft));
            }
            MobileAction::Down => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::ArrowDown));
            }
            MobileAction::Up => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::ArrowUp));
            }
            MobileAction::Right => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::ArrowRight));
            }
            MobileAction::Home => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::Home));
            }
            MobileAction::End => {
                self.on_key(&crate::keyevent::KeyEvent::named(NamedKey::End));
            }
        }
        self.request_redraw();
    }
}
