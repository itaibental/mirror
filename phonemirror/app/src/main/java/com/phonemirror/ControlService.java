package com.phonemirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Performs the computer's taps, swipes and typing. Active only if the user enables it. */
public class ControlService extends AccessibilityService {
    static ControlService instance;

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return false;
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override
    public void onInterrupt() {}

    /** Returns a message for the user when the command could not be done, otherwise null. */
    String run(JSONObject m) throws JSONException {
        switch (m.optString("t")) {
            case "g":
                gesture(m.getJSONArray("pts"));
                return null;
            case "k":
                key(m.optString("k"));
                return null;
            case "text":
                return edit(m.optString("s"), false);
            case "bksp":
                return edit("", true);
            case "enter": {
                AccessibilityNodeInfo node = focused();
                if (node != null) {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
                }
                return null;
            }
            default:
                return null;
        }
    }

    private void gesture(JSONArray points) throws JSONException {
        if (points.length() == 0) return;
        Rect screen = getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
        Path path = new Path();
        long duration = 0;
        for (int i = 0; i < points.length(); i++) {
            JSONArray p = points.getJSONArray(i);
            float x = (float) Math.min(screen.width() - 1, Math.max(0, p.getDouble(0) * screen.width()));
            float y = (float) Math.min(screen.height() - 1, Math.max(0, p.getDouble(1) * screen.height()));
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
            duration = p.getLong(2);
        }
        duration = Math.max(20, Math.min(duration, 5000));
        dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, duration))
                .build(), null, null);
    }

    private void key(String name) {
        switch (name) {
            case "back": performGlobalAction(GLOBAL_ACTION_BACK); break;
            case "home": performGlobalAction(GLOBAL_ACTION_HOME); break;
            case "recents": performGlobalAction(GLOBAL_ACTION_RECENTS); break;
            case "notifications": performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS); break;
            default: break;
        }
    }

    private AccessibilityNodeInfo focused() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        return root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    }

    private String edit(String insert, boolean backspace) {
        AccessibilityNodeInfo node = focused();
        if (node == null || !node.isEditable()) return "לחצו קודם על שדה טקסט בטלפון";
        // Password text is reported masked, so rewriting it would corrupt it.
        if (node.isPassword()) return "סיסמאות יש להקליד בטלפון עצמו";
        CharSequence current = node.getText();
        String text = current == null || node.isShowingHintText() ? "" : current.toString();
        int start = node.getTextSelectionStart(), end = node.getTextSelectionEnd();
        if (start < 0 || end < 0 || start > text.length() || end > text.length()) {
            start = end = text.length();
        }
        int from = Math.min(start, end), to = Math.max(start, end);
        if (backspace && from == to && from > 0) from = text.offsetByCodePoints(from, -1);
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                text.substring(0, from) + insert + text.substring(to));
        node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        Bundle cursor = new Bundle();
        cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, from + insert.length());
        cursor.putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, from + insert.length());
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor);
        return null;
    }
}
