package com.dwcrea.winc;

import android.app.Activity;
import android.app.NativeActivity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Winc 的 Activity：承载原生窗口，并提供输入法连接、返回键、系统栏边距与文件选择。
 *
 * <p>软键盘由 {@link WincInputView} 接入：输入法提交的文字、组字文字和退格、回车、方向键等
 * 编辑键经原生回调送回 Rust。系统栏、刘海和输入法占去的区域通过收缩 {@link SurfaceView}
 * 让出，原生窗口随之缩小，界面按新的窗口大小重新排版。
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

    private WincInputView input;
    /** 最近一次找到的原生窗口视图。 */
    private View surface;
    /** 正在进行的系统选择；没有时为 -1。 */
    private int pendingMode = -1;
    /** 另存为的默认文件名与各选择允许的扩展名（逗号分隔）。 */
    private String pendingName = "";
    private String pendingExtensions = "";

    /** 系统返回键：软键盘打开时先收起键盘，否则把 Esc 交给应用。 */
    private static native void backEvent();

    /** 系统栏、刘海与输入法占去的边距（物理像素）：左、上、右、下。 */
    private static native void insetsChanged(int left, int top, int right, int bottom);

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
            String mime = firstMime(pendingExtensions);
            intent.setType(mime != null ? mime : "*/*");
            if (pendingName != null && !pendingName.isEmpty()) {
                intent.putExtra(Intent.EXTRA_TITLE, pendingName);
            }
        } else {
            intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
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
            pendingMode = -1;
            if (resultCode != Activity.RESULT_OK || data == null || data.getData() == null) {
                pickedPath(null);
                return;
            }
            String path = uriToPath(data.getData());
            if (path == null) {
                failPending("只能选择「内部存储」中的文件或目录");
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

    /** 把系统选择器返回的 URI 换成本机路径；无法转换时返回 `null`。 */
    private String uriToPath(Uri uri) {
        String scheme = uri.getScheme();
        if ("file".equals(scheme)) {
            return uri.getPath();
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
        if (docId == null) {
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
        if (!new File(base).exists()) {
            return null;
        }
        return relative.isEmpty() ? base : base + "/" + relative;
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

    /** 系统返回键。 */
    private void onBack() {
        if (input != null && input.isActive()) {
            input.setActive(false);
        } else {
            backEvent();
        }
    }

    /** Android 13 以下（或未启用预测性返回时）的返回键入口。 */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        onBack();
    }

    /** Android 12 及以下的返回键先派给原生窗口：在原生代码之前接管，走同一个返回逻辑。 */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK && Build.VERSION.SDK_INT < 33) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()) {
                onBack();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** 监听系统栏、刘海和软键盘占去的边距，并把原生窗口缩到剩余区域；由原生代码在界面线程外调用。 */
    public void watchInsets() {
        runOnUiThread(() -> {
            View decor = getWindow().getDecorView();
            decor.setOnApplyWindowInsetsListener((view, insets) -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    int types = WindowInsets.Type.systemBars()
                            | WindowInsets.Type.displayCutout()
                            | WindowInsets.Type.ime();
                    Insets edges = insets.getInsets(types);
                    insetsChanged(edges.left, edges.top, edges.right, edges.bottom);
                    fitSurface(edges.left, edges.top, edges.right, edges.bottom);
                } else {
                    int left = insets.getSystemWindowInsetLeft();
                    int top = insets.getSystemWindowInsetTop();
                    int right = insets.getSystemWindowInsetRight();
                    int bottom = insets.getSystemWindowInsetBottom();
                    insetsChanged(left, top, right, bottom);
                    fitSurface(left, top, right, bottom);
                }
                return view.onApplyWindowInsets(insets);
            });
            decor.requestApplyInsets();
        });
    }

    /** 把原生窗口视图按边距收缩，剩余区域仍由它占满。 */
    private void fitSurface(int left, int top, int right, int bottom) {
        if (surface == null) {
            surface = findSurface(getWindow().getDecorView());
        }
        if (surface == null) {
            return;
        }
        ViewGroup.LayoutParams params = surface.getLayoutParams();
        if (!(params instanceof ViewGroup.MarginLayoutParams)) {
            return;
        }
        ViewGroup.MarginLayoutParams margins = (ViewGroup.MarginLayoutParams) params;
        if (margins.leftMargin == left && margins.topMargin == top
                && margins.rightMargin == right && margins.bottomMargin == bottom) {
            return;
        }
        margins.setMargins(left, top, right, bottom);
        surface.setLayoutParams(margins);
    }

    /** 在视图树中寻找承载原生窗口的 {@link SurfaceView}。 */
    private static View findSurface(View view) {
        if (view instanceof SurfaceView) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findSurface(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }
}
