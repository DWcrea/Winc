package com.dwcrea.winc;

import android.text.Editable;
import android.text.Selection;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.inputmethod.BaseInputConnection;

/**
 * 输入法连接：正在组字的文字是应用的预编辑文字，上屏的文字提交给应用并清空缓冲；缓冲为空时
 * 输入法要求在光标前删除，转为退格。
 */
final class WincInputConnection extends BaseInputConnection {
    private static final int COMMIT = 0;
    private static final int PREEDIT = 1;
    private static final int BACKSPACE = 2;
    private static final int ENTER = 3;
    /** 文字是编辑键的名字，如 `left`。 */
    private static final int KEY = 4;

    private final WincInputView view;
    private int batch;
    private String preedit = "";

    /** 把一条输入交给应用，由 Rust 侧注册回调。 */
    private static native void textEvent(int kind, String text);

    WincInputConnection(WincInputView view) {
        super(view, true);
        this.view = view;
    }

    /** 清空缓冲与组字状态，不通知应用。 */
    void reset() {
        getEditable().clear();
        preedit = "";
        batch = 0;
    }

    @Override
    public boolean beginBatchEdit() {
        batch++;
        return true;
    }

    @Override
    public boolean endBatchEdit() {
        if (batch > 0 && --batch == 0) {
            sync();
        }
        return batch > 0;
    }

    @Override
    public boolean setComposingText(CharSequence text, int newCursorPosition) {
        return changed(super.setComposingText(text, newCursorPosition));
    }

    @Override
    public boolean setComposingRegion(int start, int end) {
        return changed(super.setComposingRegion(start, end));
    }

    @Override
    public boolean commitText(CharSequence text, int newCursorPosition) {
        return changed(super.commitText(text, newCursorPosition));
    }

    @Override
    public boolean finishComposingText() {
        return changed(super.finishComposingText());
    }

    @Override
    public boolean setSelection(int start, int end) {
        return changed(super.setSelection(start, end));
    }

    @Override
    public boolean deleteSurroundingText(int beforeLength, int afterLength) {
        int missing = beforeLength - Math.max(Selection.getSelectionStart(getEditable()), 0);
        boolean done = changed(super.deleteSurroundingText(beforeLength, afterLength));
        backspace(missing);
        return done;
    }

    @Override
    public boolean deleteSurroundingTextInCodePoints(int beforeLength, int afterLength) {
        Editable text = getEditable();
        int end = Math.max(Selection.getSelectionStart(text), 0);
        int missing = beforeLength - Character.codePointCount(text, 0, end);
        boolean done = changed(super.deleteSurroundingTextInCodePoints(beforeLength, afterLength));
        backspace(missing);
        return done;
    }

    @Override
    public boolean performEditorAction(int action) {
        sync();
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
        if (event.getAction() != KeyEvent.ACTION_DOWN) {
            return true;
        }
        if (enter) {
            sync();
            send(ENTER, "");
        } else if (code == KeyEvent.KEYCODE_DEL) {
            deleteSurroundingText(1, 0);
        } else if (name != null) {
            finishComposingText();
            send(KEY, name);
        } else {
            finishComposingText();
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
        super.closeConnection();
        sync();
    }

    /** 不在批量编辑中时同步缓冲，并原样返回 `result`。 */
    private boolean changed(boolean result) {
        if (batch == 0) {
            sync();
        }
        return result;
    }

    /** 缓冲中光标前缺少的 `count` 个字符各转为一次退格。 */
    private void backspace(int count) {
        for (int i = 0; i < count; i++) {
            send(BACKSPACE, "");
        }
    }

    /**
     * 把组字范围以外的文字提交给应用并从缓冲中移除，把正在组字的文字作为预编辑文字送出，
     * 再告知输入法新的状态。
     */
    private void sync() {
        Editable text = getEditable();
        int start = getComposingSpanStart(text);
        int end = getComposingSpanEnd(text);
        String composing = "";
        if (start >= 0 && end > start) {
            composing = text.subSequence(start, end).toString();
            if (start > 0) {
                send(COMMIT, text.subSequence(0, start).toString());
                text.delete(0, start);
            }
        } else if (text.length() > 0) {
            send(COMMIT, text.toString());
            text.clear();
            Selection.setSelection(text, 0);
        }
        if (!composing.equals(preedit)) {
            preedit = composing;
            send(PREEDIT, composing);
        }
        view.imm.updateSelection(
                view,
                Selection.getSelectionStart(text),
                Selection.getSelectionEnd(text),
                getComposingSpanStart(text),
                getComposingSpanEnd(text));
    }

    private void send(int kind, String text) {
        if (view.active) {
            textEvent(kind, text);
        }
    }
}
