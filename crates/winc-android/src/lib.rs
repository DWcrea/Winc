//! winc 的 Android 入口：APK 加载这个共享库，系统调用 `android_main`，把 Activity 交给
//! `winc_app::run_android`，由它创建窗口和事件循环。

#![cfg(target_os = "android")]
#![allow(
    unsafe_code,
    reason = "android_main 必须导出 no_mangle 符号，供 android-activity 的胶水代码调用"
)]

/// Android 的入口，由 `android-activity` 在独立线程上调用，不返回。
#[unsafe(no_mangle)]
pub fn android_main(app: winc_app::AndroidApp) {
    winc_app::run_android(app);
}
