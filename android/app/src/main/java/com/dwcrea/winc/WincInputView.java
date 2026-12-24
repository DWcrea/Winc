package com.dwcrea.winc;

import android.content.Context;
import android.text.InputType;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/**
 * 不可见的输入视图：文字输入位置有焦点时接收输入法的连接并显示软键盘。
 */
final class WincInputView extends View {
    final InputMethodManager imm;
    /** 当前有文字输入位置持有焦点。 */
    boolean active;
    private WincInputConnection connection;

    WincInputView(Context context) {
        super(context);
        imm = context.getSystemService(InputMethodManager.class);
        setFocusable(true);
        setFocusableInTouchMode(true);
    }

    boolean isActive() {
        return active;
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return active;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo info) {
        if (!active) {
            return null;
        }
        info.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        info.imeOptions = EditorInfo.IME_ACTION_DONE
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_FLAG_NO_EXTRACT_UI;
        info.initialSelStart = 0;
        info.initialSelEnd = 0;
        connection = new WincInputConnection(this);
        return connection;
    }

    /** 焦点移到另一个文字输入位置时清空缓冲，让输入法重新开始组字。 */
    void restart() {
        if (!active) {
            return;
        }
        if (connection != null) {
            connection.reset();
        }
        imm.restartInput(this);
    }

    /** 开始文字输入并显示软键盘，或结束输入并收起软键盘。 */
    void setActive(boolean on) {
        if (on) {
            if (!active) {
                active = true;
                requestFocus();
                imm.restartInput(this);
            }
            imm.showSoftInput(this, 0);
        } else {
            if (active) {
                active = false;
                if (connection != null) {
                    connection.reset();
                }
                imm.restartInput(this);
            }
            imm.hideSoftInputFromWindow(getWindowToken(), 0);
        }
    }
}
