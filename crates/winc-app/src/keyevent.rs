//! 应用内部的按键事件。
//!
//! 桌面平台上的事件由 winit 送来；Android 上软键盘送来的退格、回车和方向键也在这里构造，
//! 与桌面按键走同一套处理，因此各处的按键处理不需要区分事件从哪里来。

use winit::event::ElementState;
use winit::keyboard::{Key, KeyLocation, PhysicalKey};

/// 一次按键（按下或松开）。
#[derive(Debug, Clone)]
pub(crate) struct KeyEvent {
    /// 与当前布局无关的物理键。
    pub physical_key: PhysicalKey,
    /// 受修饰键影响的逻辑键。
    pub logical_key: Key,
    /// 这次按键产生的文字。
    pub text: Option<String>,
    /// 键的位置（左、右或标准）。
    pub location: KeyLocation,
    /// 按下或松开。
    pub state: ElementState,
    /// 是否为按住不放产生的重复事件。
    pub repeat: bool,
    /// 不含修饰键的键：桌面平台由 winit 给出，Android 上取 `logical_key`。
    unmodified: Option<Key>,
}

impl KeyEvent {
    /// 把 winit 送来的按键事件转成应用内部的事件。
    pub(crate) fn from_winit(event: winit::event::KeyEvent) -> Self {
        #[cfg(any(
            windows,
            target_os = "macos",
            all(unix, not(any(target_os = "macos", target_os = "android")))
        ))]
        let unmodified = {
            use winit::platform::modifier_supplement::KeyEventExtModifierSupplement;
            Some(event.key_without_modifiers())
        };
        #[cfg(target_os = "android")]
        let unmodified = None;
        Self {
            physical_key: event.physical_key,
            logical_key: event.logical_key,
            text: event.text.map(|text| text.to_string()),
            location: event.location,
            state: event.state,
            repeat: event.repeat,
            unmodified,
        }
    }

    /// 不按下修饰键时的键，用于判断快捷键对应哪个键。
    pub(crate) fn key_without_modifiers(&self) -> Key {
        self.unmodified
            .clone()
            .unwrap_or_else(|| self.logical_key.clone())
    }

    /// 构造一个按下的命名键，用于 Android 软键盘送来的退格、回车和方向键等。
    #[cfg(target_os = "android")]
    pub(crate) fn named(key: winit::keyboard::NamedKey) -> Self {
        use winit::keyboard::{KeyCode, NamedKey, PhysicalKey};
        let code = match key {
            NamedKey::Backspace => KeyCode::Backspace,
            NamedKey::Enter => KeyCode::Enter,
            NamedKey::ArrowLeft => KeyCode::ArrowLeft,
            NamedKey::ArrowRight => KeyCode::ArrowRight,
            NamedKey::ArrowUp => KeyCode::ArrowUp,
            NamedKey::ArrowDown => KeyCode::ArrowDown,
            NamedKey::Home => KeyCode::Home,
            NamedKey::End => KeyCode::End,
            NamedKey::PageUp => KeyCode::PageUp,
            NamedKey::PageDown => KeyCode::PageDown,
            NamedKey::Delete => KeyCode::Delete,
            NamedKey::Tab => KeyCode::Tab,
            NamedKey::Escape => KeyCode::Escape,
            _ => unreachable!("软键盘不会送来这个命名键"),
        };
        Self {
            physical_key: PhysicalKey::Code(code),
            logical_key: Key::Named(key),
            text: None,
            location: KeyLocation::Standard,
            state: ElementState::Pressed,
            repeat: false,
            unmodified: None,
        }
    }
}
