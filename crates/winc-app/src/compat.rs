//! 平台差异的补充 trait。
//!
//! 桌面平台上这些能力由 `winit` 的对应平台扩展提供；Android 的 `winit` 没有
//! `modifier_supplement`，这里给出行为接近的最小实现。

#[cfg(target_os = "android")]
pub(crate) trait KeyEventExtModifierSupplement {
    /// 不按下的修饰键时的键，用于判断快捷键对应哪个键。
    fn key_without_modifiers(&self) -> winit::keyboard::Key;
}

#[cfg(target_os = "android")]
impl KeyEventExtModifierSupplement for winit::event::KeyEvent {
    fn key_without_modifiers(&self) -> winit::keyboard::Key {
        self.logical_key.clone()
    }
}
