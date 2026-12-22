//! Android 平台适配：经 JNI 访问软键盘输入法、系统剪贴板、深浅色外观与系统栏边距。
//!
//! 界面本身由 `winit` 与 `cpui-render` 的 Android 呈现后端绘制；这里补上桌面时代不必考虑的
//! 系统能力。Java 层的 `WincActivity` 负责软键盘与系统栏边距，输入法提交的文字和编辑键经原生
//! 回调送回事件循环（[`AndroidInput`]）。

#![allow(unsafe_code, reason = "JNI 调用需要裸指针")]
#![allow(dead_code, reason = "部分桥接接口为后续里程碑预留")]

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};

use jni::objects::{JClass, JObject, JString};
use jni::strings::JNIStr;
use jni::sys::jint;
use jni::{Env, JValue, JavaVM, NativeMethod, jni_sig, jni_str, native_method};
use winit::event_loop::EventLoopProxy;
use winit::platform::android::activity::AndroidApp;

use crate::winc::{Envelope, Recipient};

/// 系统输入法经 Java 层的输入连接送来的输入。
#[derive(Debug)]
pub(crate) enum AndroidInput {
    /// 输入法提交的文字。
    Commit(String),
    /// 输入法正在组字的文字（如拼音尚未上屏的部分）。
    Preedit(String),
    /// 输入法送来的编辑键（退格、回车、方向键等）。
    Key(AndroidKey),
}

/// 输入法送来的编辑键。
#[derive(Debug, Clone, Copy)]
pub(crate) enum AndroidKey {
    Backspace,
    Enter,
    Left,
    Right,
    Up,
    Down,
    Home,
    End,
    PageUp,
    PageDown,
    Delete,
    Tab,
    Escape,
}

static APP: OnceLock<AndroidApp> = OnceLock::new();

/// Activity 是 `WincActivity`，原生回调方法已注册。
static ACTIVITY_OK: AtomicBool = AtomicBool::new(false);

/// 焦点是否在可以输入文字的位置，即软键盘是否处于输入状态。
static TEXT_ACTIVE: AtomicBool = AtomicBool::new(false);

/// 最新一次收到的系统栏、刘海与输入法边距（物理像素）：左、上、右、下。
static INSETS: Mutex<Option<[i32; 4]>> = Mutex::new(None);

/// 事件循环的代理。JNI 回调在 Java 界面线程上运行，经它把输入送回事件循环。
static PROXY: Mutex<Option<EventLoopProxy<Envelope>>> = Mutex::new(None);

/// 实现 `WincInputConnection.textEvent(int, String)`。
#[allow(deprecated)] // 宏内部调用了已弃用的 `fetch_update`
const TEXT_EVENT: NativeMethod = native_method! {
    static fn text_event(kind: jint, text: JString) -> (),
};

/// 实现 `WincActivity.backEvent()`。
#[allow(deprecated)]
const BACK_EVENT: NativeMethod = native_method! {
    static fn back_event() -> (),
};

/// 实现 `WincActivity.insetsChanged(int, int, int, int)`。
#[allow(deprecated)]
const INSETS_CHANGED: NativeMethod = native_method! {
    static fn insets_changed(left: jint, top: jint, right: jint, bottom: jint) -> (),
};

/// 记录 Activity 并注册 `WincActivity`、`WincInputConnection` 的原生回调方法。
pub(crate) fn init(app: &AndroidApp) {
    let _ = APP.set(app.clone());
    ACTIVITY_OK.store(register_natives(), Ordering::Relaxed);
}

/// 保存事件循环的代理；输入从 Java 界面线程到达时由它唤醒事件循环。
pub(crate) fn set_proxy(proxy: EventLoopProxy<Envelope>) {
    *PROXY.lock().unwrap_or_else(|e| e.into_inner()) = Some(proxy);
}

/// 把一条输入送回当前窗口。
fn dispatch(input: AndroidInput) {
    if let Some(proxy) = PROXY.lock().unwrap_or_else(|e| e.into_inner()).as_ref() {
        let _ = proxy.send_event(Envelope {
            to: Recipient::Active,
            event: crate::app::UserEvent::AndroidInput(input),
        });
    }
}

/// 注册 Java 层的原生方法，返回 Activity 是否为 `WincActivity`。
fn register_natives() -> bool {
    with_activity(|env, activity| {
        let loader = env
            .call_method(
                activity,
                jni_str!("getClassLoader"),
                jni_sig!("()Ljava/lang/ClassLoader;"),
                &[],
            )?
            .l()?;
        let activity_class = load_class(env, &loader, "com.dwcrea.winc.WincActivity")?;
        if !env.is_instance_of(activity, &activity_class)? {
            return Ok(false);
        }
        let connection_class = load_class(env, &loader, "com.dwcrea.winc.WincInputConnection")?;
        // SAFETY: `native_method!` 的签名与 Java 声明一致，且两者都是静态方法。
        unsafe { env.register_native_methods(&connection_class, &[TEXT_EVENT]) }?;
        // SAFETY: 同上，`backEvent` 与 `insetsChanged` 由 `WincActivity` 静态声明。
        unsafe { env.register_native_methods(&activity_class, &[BACK_EVENT, INSETS_CHANGED]) }?;
        // 从现在起开始接收系统栏、刘海与输入法边距。
        env.call_method(activity, jni_str!("watchInsets"), jni_sig!("()V"), &[])?;
        Ok(true)
    })
    .unwrap_or(false)
}

/// 经 Activity 的类加载器查找应用自己的类。
fn load_class<'local>(
    env: &mut Env<'local>,
    loader: &JObject<'_>,
    name: &str,
) -> jni::errors::Result<JClass<'local>> {
    let name = JObject::from(env.new_string(name)?);
    let class = env.call_method(
        loader,
        jni_str!("loadClass"),
        jni_sig!("(Ljava/lang/String;)Ljava/lang/Class;"),
        &[JValue::Object(&name)],
    )?;
    env.cast_local::<JClass>(class.l()?)
}

/// 输入法送来提交的文字、组字文字或编辑键。
fn text_event<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    kind: jint,
    text: JString<'local>,
) -> jni::errors::Result<()> {
    let text = if text.is_null() {
        String::new()
    } else {
        text.try_to_string(env)?
    };
    let input = match kind {
        0 => AndroidInput::Commit(text),
        1 => AndroidInput::Preedit(text),
        2 => AndroidInput::Key(AndroidKey::Backspace),
        3 => AndroidInput::Key(AndroidKey::Enter),
        4 => match text.as_str() {
            "left" => AndroidInput::Key(AndroidKey::Left),
            "right" => AndroidInput::Key(AndroidKey::Right),
            "up" => AndroidInput::Key(AndroidKey::Up),
            "down" => AndroidInput::Key(AndroidKey::Down),
            "home" => AndroidInput::Key(AndroidKey::Home),
            "end" => AndroidInput::Key(AndroidKey::End),
            "pageup" => AndroidInput::Key(AndroidKey::PageUp),
            "pagedown" => AndroidInput::Key(AndroidKey::PageDown),
            "delete" => AndroidInput::Key(AndroidKey::Delete),
            "tab" => AndroidInput::Key(AndroidKey::Tab),
            "escape" => AndroidInput::Key(AndroidKey::Escape),
            _ => return Ok(()),
        },
        _ => return Ok(()),
    };
    if TEXT_ACTIVE.load(Ordering::Relaxed) {
        dispatch(input);
    }
    Ok(())
}

/// 系统返回键：当前没有弹出菜单、对话框需要关闭时作为 `Esc` 交给应用。
fn back_event<'local>(_env: &mut Env<'local>, _class: JClass<'local>) -> jni::errors::Result<()> {
    dispatch(AndroidInput::Key(AndroidKey::Escape));
    Ok(())
}

/// 记录系统栏、刘海与输入法占去的边距；`WincActivity` 同时已按它收缩了原生窗口。
fn insets_changed<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    left: jint,
    top: jint,
    right: jint,
    bottom: jint,
) -> jni::errors::Result<()> {
    *INSETS.lock().unwrap_or_else(|e| e.into_inner()) = Some([left, top, right, bottom]);
    Ok(())
}

/// 让软键盘的显示状态与输入焦点一致。
///
/// `focused` 为焦点是否在可以输入文字的位置；`switched` 为焦点是否刚从另一个位置移来，
/// 此时让输入法重新开始组字。返回是否由 Android 的输入法桥接处理。
pub(crate) fn sync_text_input(focused: bool, switched: bool) -> bool {
    if !ACTIVITY_OK.load(Ordering::Relaxed) {
        return false;
    }
    if TEXT_ACTIVE.swap(focused, Ordering::Relaxed) != focused {
        call_activity_flag(jni_str!("setTextInput"), focused);
    } else if focused && switched {
        with_activity(|env, activity| {
            env.call_method(
                activity,
                jni_str!("restartTextInput"),
                jni_sig!("()V"),
                &[],
            )?;
            Ok(())
        });
    }
    true
}

/// 调用 `WincActivity` 中接收一个布尔值的方法。
fn call_activity_flag(method: &JNIStr, on: bool) {
    with_activity(|env, activity| {
        env.call_method(activity, method, jni_sig!("(Z)V"), &[JValue::Bool(on)])?;
        Ok(())
    });
}

/// 系统深浅色设置中的夜间模式位。
const UI_MODE_NIGHT_MASK: i32 = 0x30;
const UI_MODE_NIGHT_YES: i32 = 0x20;

/// 系统当前是否为深色外观。
pub(crate) fn night_mode() -> bool {
    with_configuration(|env, config| {
        let mode = env
            .get_field(config, jni_str!("uiMode"), jni_sig!(jint))?
            .i()?;
        Ok(mode & UI_MODE_NIGHT_MASK == UI_MODE_NIGHT_YES)
    })
    .unwrap_or(false)
}

/// 读取系统剪贴板中的文本；剪贴板为空时返回 `None`。
fn clipboard_text() -> Option<String> {
    with_activity(|env, activity| {
        let Some(manager) = clipboard(env, activity)? else {
            return Ok(None);
        };
        let clip = env
            .call_method(
                &manager,
                jni_str!("getPrimaryClip"),
                jni_sig!("()Landroid/content/ClipData;"),
                &[],
            )?
            .l()?;
        if clip.is_null()
            || env
                .call_method(&clip, jni_str!("getItemCount"), jni_sig!("()I"), &[])?
                .i()?
                == 0
        {
            return Ok(None);
        }
        let item = env.call_method(
            &clip,
            jni_str!("getItemAt"),
            jni_sig!("(I)Landroid/content/ClipData$Item;"),
            &[JValue::Int(0)],
        )?;
        let text = env
            .call_method(
                &item.l()?,
                jni_str!("coerceToText"),
                jni_sig!("(Landroid/content/Context;)Ljava/lang/CharSequence;"),
                &[JValue::Object(activity)],
            )?
            .l()?;
        if text.is_null() {
            return Ok(None);
        }
        let text = env.call_method(
            &text,
            jni_str!("toString"),
            jni_sig!("()Ljava/lang/String;"),
            &[],
        )?;
        let text = env.cast_local::<JString>(text.l()?)?;
        Ok(Some(text.try_to_string(env)?))
    })
    .flatten()
}

/// 把文本写入系统剪贴板，返回是否成功。
fn set_clipboard_text(text: &str) -> bool {
    with_activity(|env, activity| {
        let Some(manager) = clipboard(env, activity)? else {
            return Ok(false);
        };
        let label = JObject::from(env.new_string("")?);
        let text = JObject::from(env.new_string(text)?);
        let clip = env.call_static_method(
            jni_str!("android/content/ClipData"),
            jni_str!("newPlainText"),
            jni_sig!(
                "(Ljava/lang/CharSequence;Ljava/lang/CharSequence;)Landroid/content/ClipData;"
            ),
            &[JValue::Object(&label), JValue::Object(&text)],
        )?;
        env.call_method(
            &manager,
            jni_str!("setPrimaryClip"),
            jni_sig!("(Landroid/content/ClipData;)V"),
            &[JValue::Object(&clip.l()?)],
        )?;
        Ok(true)
    })
    .unwrap_or(false)
}

/// 取得 Activity 的系统服务 `clipboard`。
fn clipboard<'local>(
    env: &mut Env<'local>,
    activity: &JObject<'_>,
) -> jni::errors::Result<Option<JObject<'local>>> {
    let name = JObject::from(env.new_string("clipboard")?);
    let manager = env
        .call_method(
            activity,
            jni_str!("getSystemService"),
            jni_sig!("(Ljava/lang/String;)Ljava/lang/Object;"),
            &[JValue::Object(&name)],
        )?
        .l()?;
    Ok((!manager.is_null()).then_some(manager))
}

/// 用 Activity 调用 `f`；Java 异常会被清除并返回 `None`。
fn with_activity<T>(
    f: impl FnOnce(&mut Env<'_>, &JObject<'_>) -> jni::errors::Result<T>,
) -> Option<T> {
    let app = APP.get()?;
    // SAFETY: VM 指针在进程存活期间有效。
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    let result = vm.attach_current_thread(|env| {
        env.with_local_frame(16, |env| {
            // SAFETY: android-activity 持有的全局引用；`JObject` 只借用它。
            let activity = unsafe { JObject::from_raw(env, app.activity_as_ptr().cast()) };
            f(env, &activity)
        })
    });
    result.ok()
}

/// 用 Activity 当前的 `Configuration` 调用 `f`。
fn with_configuration<T>(
    f: impl FnOnce(&mut Env<'_>, &JObject<'_>) -> jni::errors::Result<T>,
) -> Option<T> {
    with_activity(|env, activity| {
        let resources = env.call_method(
            activity,
            jni_str!("getResources"),
            jni_sig!("()Landroid/content/res/Resources;"),
            &[],
        )?;
        let config = env.call_method(
            &resources.l()?,
            jni_str!("getConfiguration"),
            jni_sig!("()Landroid/content/res/Configuration;"),
            &[],
        )?;
        f(env, &config.l()?)
    })
}

pub(crate) mod clipboard {
    //! 系统剪贴板：经 JNI 访问 `ClipboardManager`。

    /// 一个窗口使用的系统剪贴板句柄。
    #[derive(Default)]
    pub(crate) struct Clipboard;

    impl Clipboard {
        /// 打开系统剪贴板；失败时返回错误。
        pub(crate) fn new() -> Result<Self, String> {
            Ok(Self)
        }

        /// 读取剪贴板中的文本；剪贴板为空时返回空串。
        pub(crate) fn get_text(&mut self) -> Result<String, String> {
            Ok(super::clipboard_text().unwrap_or_default())
        }

        /// 写入剪贴板文本。
        pub(crate) fn set_text(&mut self, value: String) -> Result<(), String> {
            if super::set_clipboard_text(&value) {
                Ok(())
            } else {
                Err("无法写入系统剪贴板".to_owned())
            }
        }
    }
}
