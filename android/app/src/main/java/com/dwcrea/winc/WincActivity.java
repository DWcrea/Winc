package com.dwcrea.winc;

import android.app.NativeActivity;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

/**
 * Winc 的 Activity：承载原生窗口，并提供输入法连接、返回键与系统栏边距处理。
 *
 * <p>软键盘由 {@link WincInputView} 接入：输入法提交的文字、组字文字和退格、回车、方向键等
 * 编辑键经原生回调送回 Rust。系统栏、刘海和输入法占去的区域通过收缩 {@link SurfaceView}
 * 让出，原生窗口随之缩小，界面按新的窗口大小重新排版。
 */
public class WincActivity extends NativeActivity {
    private WincInputView input;
    /** 最近一次找到的原生窗口视图。 */
    private View surface;

    /** 系统返回键：软键盘打开时先收起键盘，否则把 Esc 交给应用。 */
    private static native void backEvent();

    /** 系统栏、刘海与输入法占去的边距（物理像素）：左、上、右、下。 */
    private static native void insetsChanged(int left, int top, int right, int bottom);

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

    /** 焦点移到另一个文字输入位置时让输入法重新开始组字；由原生代码调用。 */
    public void restartTextInput() {
        runOnUiThread(() -> input.restart());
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
