package com.dwcrea.winc;

import android.text.Editable;
import android.text.Selection;
import android.text.Spanned;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;

/**
 * 输入法连接：方法调用与送给应用的事件一一对应，不在回调里二次推导或清空后重发。
 *
 * <p>应用侧的组字文字只是绘制在光标处的预编辑层，不进入文档；只有提交（commit）才写入文档。
 * 因此组字过程中的退格只更新预编辑文字，超出组字长度的删除才作为文档退格发出。本地缓冲
 * {@link #getEditable()} 仅同步当前组字文本供输入法查询，提交后即清空，避免输入法把已提交文字
 * 再次带入下一次组字。
 */
final class WincInputConnection extends BaseInputConnection {
    private static final int COMMIT = 0;
    private static final int PREEDIT = 1;
    private static final int BACKSPACE = 2;
    private static final int ENTER = 3;
    /** 文字是编辑键的名字，如 `left`。 */
    private static final int KEY = 4;

    private final WincInputView view;
    private String preedit = "";

    /** 把一条输入交给应用，由 Rust 侧注册回调。 */
    private static native void textEvent(int kind, String text);

    WincInputConnection(WincInputView view) {
        super(view, true);
        this.view = view;
    }

    /** 清空本地缓冲与组字记录，不通知应用（用于焦点切换或输入连接重建）。 */
    void reset() {
        preedit = "";
        clearBuffer();
    }

    @Override
    public boolean beginBatchEdit() {
        return true;
    }

    @Override
    public boolean endBatchEdit() {
        return true;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        String value = text == null ? "" : text.toString();
        preedit = value;
        syncBufferToPreedit();
        send(PREEDIT, value);
        notifySelection();
        return true;
    }

    @Override
    public boolean setComposingRegion(int start, int end) {
        // 组字文字由 setComposingText 维护；已有组字时只同步选区，不对已提交文本建组字区间。
        syncBufferToPreedit();
        notifySelection();
        return true;
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        String value = text == null ? "" : text.toString();
        boolean hadPreedit = !preedit.isEmpty();
        preedit = "";
        clearBuffer();
        if (!value.isEmpty()) {
            send(COMMIT, value);
        } else if (hadPreedit) {
            // 输入法以空提交结束组字时，清掉应用侧预编辑文字而不写入文档。
            send(PREEDIT, "");
        }
        notifySelection();
        return true;
    }

    @Override
    public boolean finishComposingText() {
        if (!preedit.isEmpty()) {
            String value = preedit;
            preedit = "";
            clearBuffer();
            // 输入法明确要求结束组字时把这段预编辑文字提交一次；Rust 侧 Commit 会清掉预编辑层。
            send(COMMIT, value);
        } else {
            clearBuffer();
        }
        notifySelection();
        return true;
    }

    @Override
    public boolean setSelection(int start, int end) {
        if (getEditable().length() > 0) {
            return super.setSelection(start, end);
        }
        return true;
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        delete(beforeLength, afterLength);
        return true;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        delete(beforeLength, afterLength);
        return true;
    }

    @Override
    public boolean performEditorAction(int action) {
        finishComposingText();
        send(ENTER, "");
        return true;
    }

    @Override
    public boolean sendKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        String name = keyName(code);
        int c = event.getUnicodeChar(event.getMetaState());
        boolean command = event.isCtrlPressed() || event.isMetaPressed();
        boolean character = c != 0 && (c & KeyCharacterMap.COMBINING_ACCENT) == 0 && !command;
        boolean enter = code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER;
        if (!enter && code != KeyEvent.KEYCODE_DEL && name == null && !character) {
            return super.sendKeyEvent(event);
        }
        if (event.getAction() == KeyEvent.ACTION_UP) {
            return true;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }
        if (enter) {
            performEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        } else if (code == KeyEvent.KEYCODE_DEL) {
            delete(1, 0);
        } else if (name != null) {
            finishComposingText();
            send(KEY, name);
        } else {
            commitText(new String(Character.toChars(c)), 1);
        }
        return true;
    }

    /** 编辑键对应的名字；不编辑文字的键返回 null。 */
    private static String keyName(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return "left";
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return "right";
            case KeyEvent.KEYCODE_DPAD_UP:
                return "up";
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return "down";
            case KeyEvent.KEYCODE_MOVE_HOME:
                return "home";
            case KeyEvent.KEYCODE_MOVE_END:
                return "end";
            case KeyEvent.KEYCODE_PAGE_UP:
                return "pageup";
            case KeyEvent.KEYCODE_PAGE_DOWN:
                return "pagedown";
            case KeyEvent.KEYCODE_FORWARD_DEL:
                return "delete";
            case KeyEvent.KEYCODE_TAB:
                return "tab";
            case KeyEvent.KEYCODE_ESCAPE:
                return "escape";
            default:
                return null;
        }
    }

    @Override
    public void closeConnection() {
        if (view.active) {
            finishComposingText();
        }
        reset();
        super.closeConnection();
    }

    /** 先删组字文字，组字不够删的部分各转为一次文档退格；`afterLength` 转为向前删除键。 */
    private void delete(int beforeLength, int afterLength) {
        int remaining = Math.max(0, beforeLength);
        if (!preedit.isEmpty()) {
            int chars = preedit.codePointCount(0, preedit.length());
            int take = Math.min(chars, remaining);
            String next = "";
            if (take > 0) {
                int endIndex = preedit.offsetByCodePoints(0, chars - take);
                next = preedit.substring(0, endIndex);
            }
            remaining -= take;
            preedit = next;
            syncBufferToPreedit();
            send(PREEDIT, next);
        }
        for (int i = 0; i < remaining; i++) {
            send(BACKSPACE, "");
        }
        int after = Math.max(0, afterLength);
        for (int i = 0; i < after; i++) {
            send(KEY, "delete");
        }
        notifySelection();
    }

    private void syncBufferToPreedit() {
        Editable buffer = getEditable();
        buffer.clear();
        if (!preedit.isEmpty()) {
            buffer.append(preedit);
            Selection.setSelection(buffer, preedit.length(), preedit.length());
            buffer.setSpan(this, 0, preedit.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private void clearBuffer() {
        Editable buffer = getEditable();
        if (buffer.length() > 0) {
            buffer.clear();
        }
    }

    private void notifySelection() {
        int len = preedit.length();
        view.imm.updateSelection(
                view,
                len,
                len,
                len > 0 ? 0 : -1,
                len > 0 ? len : -1);
    }

    private void send(int kind, String text) {
        if (view.active) {
            textEvent(kind, text);
        }
    }
}
