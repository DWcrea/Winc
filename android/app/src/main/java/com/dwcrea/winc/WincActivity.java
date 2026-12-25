package com.dwcrea.winc;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Winc 的 Activity：承载原生窗口，并提供输入法连接、返回键、系统栏边距与文件选择。
 *
 * <p>软键盘由 {@link WincInputView} 接入：输入法提交的文字、组字文字和退格、回车、方向键等
 * 编辑键经原生回调送回 Rust。Android 17 强制边到边绘制，渲染直接占用整个窗口 Surface（没有
 * 子 SurfaceView 可收缩），因此系统栏、刘海、手势条与输入法边距经原生回调送进 Rust，由布局
 * 按安全区自行内缩。
 *
 * <p>文件与目录选择使用系统的存储访问框架（SAF），选中的项目转换为本机路径交回 Rust：
 * 「所有文件访问」权限用于读写选中的目录，Android 10 及以下改用运行时存储权限。
 */
public class WincActivity extends NativeActivity {
    /** 系统选择器：选择文件。 */
    private static final int MODE_FILE = 0;
    /** 系统选择器：选择目录。 */
    private static final int MODE_FOLDER = 1;
    /** 系统选择器：另存为新文件。 */
    private static final int MODE_SAVE = 2;

    private static final int REQUEST_PICK = 0x5701;
    private static final int REQUEST_STORAGE = 0x5702;
    /** 持久化记录「本地副本路径 -> SAF content:// URI」映射的偏好表。 */
    private static final String PREFS_SAF_URIS = "winc_saf_uris";

    private WincInputView input;
    /** 正在进行的系统选择；没有时为 -1。 */
    private int pendingMode = -1;
    /** 另存为的默认文件名与各选择允许的扩展名（逗号分隔）。 */
    private String pendingName = "";
    private String pendingExtensions = "";

    /** 系统返回键：软键盘打开时先收起键盘，否则把 Esc 交给应用。 */
    private static native void backEvent();

    /** 系统栏、刘海与输入法占去的边距（物理像素）：左、上、右、下；imeVisible 为 1 表示软键盘可见，-1 表示无法查询。 */
    private static native void insetsChanged(int left, int top, int right, int bottom, int imeVisible);

    /** 系统选择器选中的本机路径；`null` 表示取消。 */
    private static native void pickedPath(String path);

    /** 系统选择器或权限申请无法完成，`message` 为说明。 */
    private static native void pickFailed(String message);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        input = new WincInputView(this);
        addContentView(input, new ViewGroup.LayoutParams(1, 1));
        if (Build.VERSION.SDK_INT >= 33) {
            OnBackInvokedCallback callback = this::onBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
        }
        watchInsets();
    }

    /** 开始文字输入并显示软键盘，或结束输入并收起软键盘；由原生代码调用。 */
    public void setTextInput(boolean on) {
        runOnUiThread(() -> input.setActive(on));
    }

    /**
     * 系统栏图标的深浅跟随应用主题；由原生代码在主题变化时调用。
     *
     * @param dark 应用是否使用深色主题：深色主题用浅色图标，浅色主题用深色图标
     */
    public void setSystemBars(boolean dark) {
        runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                    controller.setSystemBarsAppearance(dark ? 0 : light, light);
                }
            } else {
                View decor = getWindow().getDecorView();
                int flags = decor.getSystemUiVisibility();
                if (dark) {
                    flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                } else {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                decor.setSystemUiVisibility(flags);
            }
        });
    }

    /** 焦点移到另一个文字输入位置时让输入法重新开始组字；由原生代码调用。 */
    public void restartTextInput() {
        runOnUiThread(() -> input.restart());
    }

    /**
     * 打开系统的文件或目录选择器；由原生代码调用。
     *
     * @param mode {@link #MODE_FILE}、{@link #MODE_FOLDER} 或 {@link #MODE_SAVE}
     * @param fileName 另存为的默认文件名
     * @param extensions 允许的扩展名，以逗号分隔；为空时不筛选
     */
    public void pickPath(int mode, String fileName, String extensions) {
        runOnUiThread(() -> {
            pendingMode = mode;
            pendingName = fileName == null ? "" : fileName;
            pendingExtensions = extensions == null ? "" : extensions;
            whenStorageAllowed(this::launchPicker);
        });
    }

    /** 有足够的存储访问权限时执行 `next`，否则先申请权限并在授权后继续。 */
    private void whenStorageAllowed(Runnable next) {
        if (Build.VERSION.SDK_INT >= 30) {
            if (Environment.isExternalStorageManager()) {
                next.run();
                return;
            }
            try {
                Intent intent = new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(intent, REQUEST_STORAGE);
            } catch (Exception e) {
                try {
                    startActivityForResult(
                            new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                            REQUEST_STORAGE);
                } catch (Exception again) {
                    failPending("无法打开「所有文件访问」设置页：" + again.getMessage());
                }
            }
        } else {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                next.run();
                return;
            }
            requestPermissions(new String[] {
                    android.Manifest.permission.READ_EXTERNAL_STORAGE,
                    android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            }, REQUEST_STORAGE);
        }
    }

    /** 按当前选择打开系统选择器。 */
    private void launchPicker() {
        Intent intent;
        if (pendingMode == MODE_FOLDER) {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            // 尽量从「内部存储」开始浏览（设备不支持时系统选择器会忽略）。
            try {
                intent.putExtra(
                        DocumentsContract.EXTRA_INITIAL_URI,
                        DocumentsContract.buildDocumentUri(
                                "com.android.externalstorage.documents", "primary:"));
            } catch (Exception ignored) {
                // 初始位置只是便利，不影响选择。
            }
        } else if (pendingMode == MODE_SAVE) {
            intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            String mime = firstMime(pendingExtensions);
            intent.setType(mime != null ? mime : "*/*");
            if (pendingName != null && !pendingName.isEmpty()) {
                intent.putExtra(Intent.EXTRA_TITLE, pendingName);
            }
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            String[] types = allMimes(pendingExtensions);
            if (types.length > 0) {
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_MIME_TYPES, types);
            } else {
                intent.setType("*/*");
            }
        }
        try {
            startActivityForResult(intent, REQUEST_PICK);
        } catch (Exception e) {
            failPending("无法打开系统文件选择器：" + e.getMessage());
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_PICK) {
            int mode = pendingMode;
            String fallbackName = pendingName;
            pendingMode = -1;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                pickedPath(null);
                return;
            }
            Uri uri = data.getData();
            takePersistablePermission(uri, data.getFlags());
            String path = uriToPath(uri, mode, fallbackName);
            if (path == null) {
                failPending(mode == MODE_FOLDER
                        ? "只能选择可直接访问的本地目录"
                        : "无法打开所选文件");
                return;
            }
            pickedPath(path);
            return;
        }
        if (requestCode == REQUEST_STORAGE) {
            if (pendingMode < 0) {
                return;
            }
            if (Build.VERSION.SDK_INT >= 30) {
                if (Environment.isExternalStorageManager()) {
                    launchPicker();
                } else {
                    failPending("需要「所有文件访问」权限才能打开手机上的文件");
                }
            } else if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                launchPicker();
            } else {
                failPending("需要存储权限才能打开手机上的文件");
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] granted) {
        if (requestCode == REQUEST_STORAGE && pendingMode >= 0) {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED) {
                launchPicker();
            } else {
                failPending("需要存储权限才能打开手机上的文件");
            }
            return;
        }
        super.onRequestPermissionsResult(requestCode, permissions, granted);
    }

    /** 选择无法完成：提示原因并清掉待处理的选择。 */
    private void failPending(String message) {
        pendingMode = -1;
        if (message != null && !message.isEmpty()) {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
        pickFailed(message == null ? "" : message);
    }

    /**
     * 尽量持久化系统选择器授予的读写 URI 权限，使应用重启后从「最近打开」进入仍能回写原文件。
     */
    private void takePersistablePermission(Uri uri, int intentFlags) {
        if (!"content".equals(uri.getScheme())) {
            return;
        }
        int take = intentFlags & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (take == 0) {
            take = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, take);
        } catch (SecurityException | UnsupportedOperationException ignored) {
            try {
                getContentResolver().takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignoredAgain) {
            }
        }
    }

    /**
     * 把系统选择器返回的 URI 换成本机路径：能映射到本地真实文件时原地打开/保存；来自「下载内容」
     * 等 Provider 的非路径 URI 映射到应用私有哈希子目录，并持久化记录本地路径与原 URI 的映射，
     * 保存时由 {@link #syncSavedFile(String)} 自动回写（目录选择不做复制）。无法得到路径返回 `null`。
     */
    private String uriToPath(Uri uri, int mode, String fallbackName) {
        String direct = directPathOf(uri);
        if (mode == MODE_FOLDER) {
            return (direct != null && new File(direct).exists()) ? direct : null;
        }
        if (direct != null) {
            File file = new File(direct);
            if (mode == MODE_SAVE ? (file.exists() && file.canWrite()) : file.exists()) {
                return direct;
            }
        }
        return prepareMappedCopy(uri, fallbackName, mode != MODE_SAVE);
    }

    /** 把 `file:` 或外部存储文档 URI 换算为文件系统路径，无法直接换算时返回 `null`。 */
    private String directPathOf(Uri uri) {
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            String p = uri.getPath();
            return p == null || p.isEmpty() ? null : new File(p).getAbsolutePath();
        }
        if (!"content".equals(scheme)) {
            return null;
        }
        String docId;
        try {
            if (DocumentsContract.isTreeUri(uri)) {
                docId = DocumentsContract.getTreeDocumentId(uri);
            } else {
                docId = DocumentsContract.getDocumentId(uri);
            }
        } catch (Exception e) {
            return null;
        }
        if (docId == null || docId.startsWith("msd:") || docId.startsWith("msf:")) {
            return null;
        }
        if (docId.startsWith("raw:")) {
            String path = docId.substring(4);
            return new File(path).getAbsolutePath();
        }
        int colon = docId.indexOf(':');
        if (colon < 0) {
            return null;
        }
        String volume = docId.substring(0, colon);
        String relative = docId.substring(colon + 1);
        String base;
        if ("primary".equalsIgnoreCase(volume)) {
            base = Environment.getExternalStorageDirectory().getAbsolutePath();
        } else if ("home".equalsIgnoreCase(volume)) {
            base = Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_DOCUMENTS).getAbsolutePath();
        } else {
            base = "/storage/" + volume;
        }
        return relative.isEmpty() ? base : base + "/" + relative;
    }

    /**
     * 为非路径 SAF URI 在应用私有 `files/picked/<uri-hash>/<文件名>` 建立隔离副本（避免不同来源
     * 同名文件互相覆盖），并在 SharedPreferences 中持久化记录 `副本路径 -> 原 URI` 映射。
     *
     * @param copyContent 为真时从原 URI 读出内容写入副本（打开文件）；为假时只准备目标路径供 Rust 写出（另存为）
     */
    private String prepareMappedCopy(Uri uri, String fallbackName, boolean copyContent) {
        String name = null;
        try (Cursor cursor = getContentResolver().query(
                uri, new String[] { "_display_name" }, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex("_display_name");
                if (idx >= 0) {
                    name = cursor.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        if (name != null) {
            name = new File(name).getName();
        }
        if ((name == null || name.trim().isEmpty()) && fallbackName != null && !fallbackName.trim().isEmpty()) {
            name = new File(fallbackName).getName();
        }
        if (name == null || name.trim().isEmpty()) {
            name = "opened.txt";
        }
        File dir = new File(new File(getFilesDir(), "picked"), uriKey(uri));
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        File target = new File(dir, name);
        if (copyContent) {
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(target)) {
                if (in == null) {
                    return null;
                }
                byte[] buffer = new byte[16384];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
                out.flush();
            } catch (Exception e) {
                return null;
            }
        }
        rememberSafMapping(target, uri);
        return target.getAbsolutePath();
    }

    /** 为 URI 生成稳定的 16 位十六进制子目录名，用于隔离同名文件。 */
    private static String uriKey(Uri uri) {
        String raw = uri.toString();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i] & 0xff));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /** 持久化记录本地副本路径与其对应的 SAF URI（同时登记绝对路径和规范路径以防软链差异）。 */
    private void rememberSafMapping(File target, Uri uri) {
        SharedPreferences.Editor editor = getSharedPreferences(PREFS_SAF_URIS, MODE_PRIVATE).edit();
        String uriString = uri.toString();
        editor.putString(target.getAbsolutePath(), uriString);
        try {
            String canonical = target.getCanonicalPath();
            if (!canonical.equals(target.getAbsolutePath())) {
                editor.putString(canonical, uriString);
            }
        } catch (Exception ignored) {
        }
        editor.apply();
    }

    /**
     * 将已保存的本地副本同步回写到其映射的 SAF 原 URI；由原生代码在保存完成后调用。
     *
     * @param localPath 本地文件绝对路径
     * @return 无需回写或回写成功时返回空串；回写失败时返回错误原因说明
     */
    public String syncSavedFile(String localPath) {
        if (localPath == null || localPath.isEmpty()) {
            return "";
        }
        SharedPreferences prefs = getSharedPreferences(PREFS_SAF_URIS, MODE_PRIVATE);
        String uriString = prefs.getString(localPath, null);
        if (uriString == null || uriString.isEmpty()) {
            try {
                uriString = prefs.getString(new File(localPath).getCanonicalPath(), null);
            } catch (Exception ignored) {
            }
        }
        if (uriString == null || uriString.isEmpty()) {
            return "";
        }
        File source = new File(localPath);
        if (!source.exists()) {
            return "本地副本不存在";
        }
        Uri uri = Uri.parse(uriString);
        try (InputStream in = new FileInputStream(source);
             OutputStream out = openWriteStream(uri)) {
            if (out == null) {
                return "目标提供方不支持写入";
            }
            byte[] buffer = new byte[16384];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            out.flush();
            return "";
        } catch (SecurityException e) {
            return "原文件写入权限已失效或为只读";
        } catch (Exception e) {
            String msg = e.getMessage();
            return (msg == null || msg.isEmpty()) ? e.getClass().getSimpleName() : msg;
        }
    }

    /** 打开 SAF URI 的写入流：优先以截断模式 "wt" 打开，提供方不支持时回退到 "w"。 */
    private OutputStream openWriteStream(Uri uri) throws Exception {
        try {
            OutputStream out = getContentResolver().openOutputStream(uri, "wt");
            if (out != null) {
                return out;
            }
        } catch (IllegalArgumentException | UnsupportedOperationException ignored) {
        }
        return getContentResolver().openOutputStream(uri, "w");
    }

    /** 第一个扩展名对应的 MIME 类型；没有时返回 `null`。 */
    private static String firstMime(String extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return null;
        }
        for (String part : extensions.split(",")) {
            String mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(part.trim().toLowerCase());
            if (mime != null) {
                return mime;
            }
        }
        return null;
    }

    /** 各扩展名对应的 MIME 类型，去重；没有扩展名时为空。 */
    private static String[] allMimes(String extensions) {
        if (extensions == null || extensions.isEmpty()) {
            return new String[0];
        }
        List<String> list = new ArrayList<>();
        for (String part : extensions.split(",")) {
            String mime = MimeTypeMap.getSingleton()
                    .getMimeTypeFromExtension(part.trim().toLowerCase());
            if (mime != null && !list.contains(mime)) {
                list.add(mime);
            }
        }
        return list.toArray(new String[0]);
    }

    /** 系统返回键（Android 13 及以上由 OnBackInvokedCallback 调用；低版本经原生输入队列由 Rust 处理）。 */
    private void onBack() {
        try {
            backEvent();
        } catch (UnsatisfiedLinkError ignored) {
            // 原生库尚未完成注册时忽略极早期的返回事件。
        }
    }

    /** 监听系统栏、刘海、手势安全区和软键盘占去的边距并上报给原生布局；由原生代码在界面线程外调用。 */
    public void watchInsets() {
        runOnUiThread(() -> {
            View decor = getWindow().getDecorView();
            decor.setOnApplyWindowInsetsListener((view, insets) -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    int types = WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime()
                            | WindowInsets.Type.mandatorySystemGestures();
                    Insets edges = insets.getInsets(types);
                    int imeVisible = insets.isVisible(WindowInsets.Type.ime()) ? 1 : 0;
                    insetsChanged(edges.left, edges.top, edges.right, edges.bottom, imeVisible);
                } else {
                    int left = insets.getSystemWindowInsetLeft();
                    int top = insets.getSystemWindowInsetTop();
                    int right = insets.getSystemWindowInsetRight();
                    int bottom = insets.getSystemWindowInsetBottom();
                    insetsChanged(left, top, right, bottom, -1);
                }
                return view.onApplyWindowInsets(insets);
            });
            decor.requestApplyInsets();
        });
    }
}
