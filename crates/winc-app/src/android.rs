//! Android 平台适配：入口、剪贴板等经 JNI 访问系统能力的桥接。
//!
//! 目前是 M0 阶段的最小实现：窗口、事件循环由 `winit` 提供，渲染由 `cpui-render` 的 Android
//! 呈现后端完成；这里先提供剪贴板的进程内实现，后续换成经 JNI 访问系统剪贴板服务。

#![allow(dead_code)]

pub(crate) mod clipboard {
    //! 剪贴板：先使用进程内的一份文本，后续换成系统 `ClipboardManager`（JNI）。

    use std::sync::{Mutex, OnceLock, PoisonError};

    fn text() -> &'static Mutex<String> {
        static TEXT: OnceLock<Mutex<String>> = OnceLock::new();
        TEXT.get_or_init(|| Mutex::new(String::new()))
    }

    /// 一个窗口使用的系统剪贴板句柄。
    #[derive(Default)]
    pub(crate) struct Clipboard;

    impl Clipboard {
        /// 打开系统剪贴板；失败时返回错误。
        pub(crate) fn new() -> Result<Self, String> {
            Ok(Self)
        }

        /// 读取剪贴板中的文本。
        pub(crate) fn get_text(&mut self) -> Result<String, String> {
            Ok(text().lock().unwrap_or_else(PoisonError::into_inner).clone())
        }

        /// 写入剪贴板文本。
        pub(crate) fn set_text(&mut self, value: String) -> Result<(), String> {
            *text().lock().unwrap_or_else(PoisonError::into_inner) = value;
            Ok(())
        }
    }
}
