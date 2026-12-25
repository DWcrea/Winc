//! Android 平台适配：经 JNI 访问软键盘输入法、系统剪贴板、深浅色外观与系统栏边距。
//!
//! 界面本身由 `winit` 与 `cpui-render` 的 Android 呈现后端绘制；这里补上桌面时代不必考虑的
//! 系统能力。Java 层的 `WincActivity` 负责软键盘与系统栏边距，输入法提交的文字和编辑键经原生
//! 回调送回事件循环（[`AndroidInput`]）。

#![allow(unsafe_code, reason = "JNI 调用需要裸指针")]
#![allow(dead_code, reason = "部分桥接接口为后续里程碑预留")]

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Mutex, OnceLock};

use jni::objects::{JClass, JObject, JString};
use jni::strings::JNIStr;
use jni::sys::jint;
use jni::{Env, JValue, JavaVM, NativeMethod, jni_sig, jni_str, native_method};
use winit::event_loop::EventLoopProxy;
use winit::platform::android::activity::AndroidApp;

use crate::app::Pick;
use crate::winc::{Envelope, Recipient};

/// 系统输入法经 Java 层的输入连接送来的输入。
#[derive(Debug)]
pub(crate) enum AndroidInput {
    /// 系统安全区边距发生变化（状态栏、挖孔、导航栏或软键盘高度变化），需要重新布局。
    Insets,
    /// 系统返回键（Android 13 及以上经 `OnBackInvokedCallback` 送入）。
    Back,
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

/// 当前是否已通过 `setTextInput(true)` 让输入视图处于激活状态。
static TEXT_ACTIVE: AtomicBool = AtomicBool::new(false);

/// 用户刚用返回键收起软键盘：同一输入焦点保持期间不自动再弹出，直到焦点切换或再次点击。
static IME_HIDDEN: AtomicBool = AtomicBool::new(false);

/// 系统软键盘窗口当前是否可见（由 `insets_changed` 上报）。
static IME_VISIBLE: AtomicBool = AtomicBool::new(false);

/// 是否收到过有效的系统软键盘可见性上报；收到后 [`soft_keyboard_visible`] 以 `IME_VISIBLE` 为准。
static INSETS_KNOWN: AtomicBool = AtomicBool::new(false);

/// 最新一次收到的系统栏、刘海与输入法边距（物理像素）：左、上、右、下。
static INSETS: Mutex<Option<[i32; 4]>> = Mutex::new(None);

/// 事件循环的代理。JNI 回调在 Java 界面线程上运行，经它把输入送回事件循环。
static PROXY: Mutex<Option<EventLoopProxy<Envelope>>> = Mutex::new(None);

/// 正在等待系统文件选择器结果的请求；结果返回后由 `complete_pick` 取走。
static PENDING_PICK: Mutex<Option<Pick>> = Mutex::new(None);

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

/// 实现 `WincActivity.insetsChanged(int, int, int, int, int)`。
#[allow(deprecated)]
const INSETS_CHANGED: NativeMethod = native_method! {
    static fn insets_changed(left: jint, top: jint, right: jint, bottom: jint, ime_visible: jint) -> (),
};

/// 实现 `WincActivity.pickedPath(String)`：系统选择器选中的本机路径，`null` 表示取消。
#[allow(deprecated)]
const PICKED_PATH: NativeMethod = native_method! {
    static fn picked_path(path: JString) -> (),
};

/// 实现 `WincActivity.pickFailed(String)`：系统选择器或权限申请无法完成。
#[allow(deprecated)]
const PICK_FAILED: NativeMethod = native_method! {
    static fn pick_failed(message: JString) -> (),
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
        // SAFETY: 同上，`backEvent`、`insetsChanged`、`pickedPath` 与 `pickFailed` 由
        // `WincActivity` 静态声明。
        unsafe {
            env.register_native_methods(
                &activity_class,
                &[BACK_EVENT, INSETS_CHANGED, PICKED_PATH, PICK_FAILED],
            )
        }?;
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

/// 系统返回键（Android 13 及以上）：送回事件循环，与原生输入队列里的返回键走同一处理。
fn back_event<'local>(_env: &mut Env<'local>, _class: JClass<'local>) -> jni::errors::Result<()> {
    dispatch(AndroidInput::Back);
    Ok(())
}

/// 记录系统栏、刘海与输入法占去的边距；`WincActivity` 同时已按它收缩了原生窗口。
/// `ime_visible` 为 1 表示软键盘窗口可见，0 表示不可见，负数表示该系统版本无法查询。
fn insets_changed<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    left: jint,
    top: jint,
    right: jint,
    bottom: jint,
    ime_visible: jint,
) -> jni::errors::Result<()> {
    let edges = [left, top, right, bottom];
    let changed = {
        let mut slot = INSETS.lock().unwrap_or_else(|e| e.into_inner());
        let prev = *slot;
        *slot = Some(edges);
        prev != Some(edges)
    };
    if ime_visible >= 0 {
        IME_VISIBLE.store(ime_visible != 0, Ordering::Relaxed);
        INSETS_KNOWN.store(true, Ordering::Relaxed);
    }
    if changed {
        dispatch(AndroidInput::Insets);
    }
    Ok(())
}

/// 最新一次收到的系统安全区边距（物理像素）：左、上、右、下；未收到时全为 0。
pub(crate) fn insets() -> [i32; 4] {
    let guard = INSETS.lock().unwrap_or_else(|e| e.into_inner());
    (*guard).unwrap_or([0; 4])
}

/// 系统选择器返回了选中的本机路径；`path` 为 `None` 表示用户取消。
fn picked_path<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    path: JString<'local>,
) -> jni::errors::Result<()> {
    let path = if path.is_null() {
        None
    } else {
        Some(PathBuf::from(path.try_to_string(env)?))
    };
    complete_pick(path);
    Ok(())
}

/// 系统选择器或权限申请无法完成：按取消处理，原因已由 Java 层提示。
fn pick_failed<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    message: JString<'local>,
) -> jni::errors::Result<()> {
    if !message.is_null() {
        let _ = message.try_to_string(env);
    }
    complete_pick(None);
    Ok(())
}

/// 把选择结果交给等待中的请求。
fn complete_pick(path: Option<PathBuf>) {
    let kind = PENDING_PICK.lock().unwrap_or_else(|e| e.into_inner()).take();
    if let Some(kind) = kind
        && let Some(proxy) = PROXY.lock().unwrap_or_else(|e| e.into_inner()).as_ref()
    {
        let _ = proxy.send_event(Envelope {
            to: Recipient::Active,
            event: crate::app::UserEvent::Picked(kind, path),
        });
    }
}

/// 弹出 Android 系统的文件或目录选择器；选中的路径经 [`picked_path`] 送回事件循环。
///
/// `mode`：0 选择文件，1 选择目录，2 另存为。`extensions` 为允许的扩展名（不含点），为空时不筛选。
pub(crate) fn pick(kind: Pick, mode: i32, file_name: &str, extensions: &[&str]) {
    if !ACTIVITY_OK.load(Ordering::Relaxed) {
        complete_pick(None);
        return;
    }
    *PENDING_PICK.lock().unwrap_or_else(|e| e.into_inner()) = Some(kind);
    let joined = extensions.join(",");
    let called = with_activity(|env, activity| {
        let name = JObject::from(env.new_string(file_name)?);
        let exts = JObject::from(env.new_string(&joined)?);
        env.call_method(
            activity,
            jni_str!("pickPath"),
            jni_sig!("(ILjava/lang/String;Ljava/lang/String;)V"),
            &[
                JValue::Int(mode),
                JValue::Object(&name),
                JValue::Object(&exts),
            ],
        )?;
        Ok(())
    });
    if called.is_none() {
        complete_pick(None);
    }
}

/// 若 `path` 是由 Android SAF 复制导入或另存为映射的本地副本，则将其最新内容回写到原 SAF URI。
///
/// 无需回写或回写成功时返回 `Ok(())`；回写失败时返回失败原因说明（本地副本仍保留）。
pub(crate) fn sync_saved_file(path: &std::path::Path) -> Result<(), String> {
    if !ACTIVITY_OK.load(Ordering::Relaxed) {
        return Ok(());
    }
    let Some(path_str) = path.to_str() else {
        return Ok(());
    };
    let result = with_activity(|env, activity| {
        let arg = JObject::from(env.new_string(path_str)?);
        let ret = env
            .call_method(
                activity,
                jni_str!("syncSavedFile"),
                jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                &[JValue::Object(&arg)],
            )?
            .l()?;
        if ret.is_null() {
            return Ok(String::new());
        }
        let text = env.cast_local::<JString>(ret)?;
        text.try_to_string(env)
    });
    match result {
        Some(err) if !err.is_empty() => Err(err),
        _ => Ok(()),
    }
}

/// 让软键盘的显示状态与输入焦点一致。
///
/// `focused` 为焦点是否在可以输入文字的位置；`switched` 为焦点是否刚从另一个位置移来，
/// 此时让输入法重新开始组字并解除返回键收起键盘的抑制。返回是否由 Android 的输入法桥接处理。
pub(crate) fn sync_text_input(focused: bool, switched: bool) -> bool {
    if !ACTIVITY_OK.load(Ordering::Relaxed) {
        return false;
    }
    if switched {
        IME_HIDDEN.store(false, Ordering::Relaxed);
    }
    let active = focused && !IME_HIDDEN.load(Ordering::Relaxed);
    if TEXT_ACTIVE.swap(active, Ordering::Relaxed) != active {
        call_activity_flag(jni_str!("setTextInput"), active);
    } else if active && switched {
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

/// 软键盘当前是否显示：优先采用系统边距上报的实际可见性，避免键盘被系统自行收起后误判。
pub(crate) fn soft_keyboard_visible() -> bool {
    if INSETS_KNOWN.load(Ordering::Relaxed) {
        IME_VISIBLE.load(Ordering::Relaxed)
    } else {
        TEXT_ACTIVE.load(Ordering::Relaxed)
    }
}

/// 收起软键盘但保留输入焦点；在用户切换焦点或再次点击输入位置前不再自动弹出。
pub(crate) fn hide_soft_keyboard() {
    IME_HIDDEN.store(true, Ordering::Relaxed);
    TEXT_ACTIVE.store(false, Ordering::Relaxed);
    IME_VISIBLE.store(false, Ordering::Relaxed);
    call_activity_flag(jni_str!("setTextInput"), false);
}

/// 用户点击了界面：解除返回键收起键盘的抑制，若焦点仍在输入位置则重新允许软键盘弹出。
pub(crate) fn clear_ime_hidden() {
    if IME_HIDDEN.swap(false, Ordering::Relaxed) {
        TEXT_ACTIVE.store(false, Ordering::Relaxed);
    }
}

/// 让系统栏（状态栏、导航栏）图标的深浅跟随应用主题：`dark` 为应用是否使用深色主题。
pub(crate) fn sync_system_bars(dark: bool) {
    if !ACTIVITY_OK.load(Ordering::Relaxed) {
        return;
    }
    call_activity_flag(jni_str!("setSystemBars"), dark);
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
