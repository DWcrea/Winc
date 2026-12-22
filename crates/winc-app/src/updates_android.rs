//! Android 上的「应用内更新」占位实现：接口与 `updates.rs` 相同，但没有任何更新通道。
//!
//! Android 版由应用市场或安装 APK 更新，应用内不做自更新，检查更新一律当作已完成。

use crate::winc::UpdateState;

/// 找到新版本以后怎样取得它。
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Delivery {
    /// 由应用下载、核对后安装。
    Install,
    /// 由 pacman 从 Winc 的软件源更新。
    Pacman,
    /// 由 Scoop 更新。
    Scoop,
    /// 只提醒，从下载页取得。
    Download,
}

/// 不启用更新检查。
pub fn start(
    _found: impl Fn(Option<String>) + Send + Sync + 'static,
    _state: impl Fn(UpdateState) + Send + Sync + 'static,
    _tick: impl Fn() + Send + 'static,
) -> bool {
    false
}

/// Android 不由应用自己更新。
pub fn delivery() -> Option<Delivery> {
    None
}

/// 不检查更新。
pub fn check() {}

/// 不安装更新。
pub fn install() {}

/// 不重新启动。
pub fn restart() {}

/// 不取消重新启动。
pub fn cancel_restart() {}

/// 退出后不重新启动。
pub fn after_exit() -> bool {
    false
}
