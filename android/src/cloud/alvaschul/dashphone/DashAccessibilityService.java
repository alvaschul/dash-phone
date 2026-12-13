package cloud.alvaschul.dashphone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Rect;
import android.os.Bundle;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class DashAccessibilityService extends AccessibilityService {
    static volatile DashAccessibilityService instance;

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        LogStore.add("Accessibility service connected");
        // Persistence path after reboot: accessibility services restart with
        // the system, so (re)start the connection + foreground service here.
        ConnectionManager.get().start(this);
        PhoneService.start(this);
        ConnectionManager.get().sendStatus();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // No event harvesting: the tree is read only on an explicit ui_dump /
        // click_text / type_text command.
    }

    @Override
    public void onInterrupt() {}

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        ConnectionManager.get().sendStatus();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    // ---- gestures -------------------------------------------------------

    private boolean gesture(Path path, long durationMs) throws Exception {
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(new GestureDescription.StrokeDescription(path, 0, Math.max(1, durationMs)));
        final CountDownLatch latch = new CountDownLatch(1);
        final boolean[] ok = {false};
        boolean dispatched = dispatchGesture(builder.build(), new GestureResultCallback() {
            @Override public void onCompleted(GestureDescription g) { ok[0] = true; latch.countDown(); }
            @Override public void onCancelled(GestureDescription g) { ok[0] = false; latch.countDown(); }
        }, null);
        if (!dispatched) throw new Exception("Gesture dispatch refused by system");
        if (!latch.await(durationMs + 5000, TimeUnit.MILLISECONDS)) {
            throw new Exception("Gesture timed out");
        }
        if (!ok[0]) throw new Exception("Gesture cancelled by system");
        return true;
    }

    void tap(float x, float y) throws Exception {
        Path p = new Path();
        p.moveTo(x, y);
        gesture(p, 60);
    }

    void longPress(float x, float y, long durationMs) throws Exception {
        Path p = new Path();
        p.moveTo(x, y);
        gesture(p, durationMs);
    }

    void swipe(float x1, float y1, float x2, float y2, long durationMs) throws Exception {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        gesture(p, durationMs);
    }

    // ---- keys -----------------------------------------------------------

    void key(String name) throws Exception {
        int action;
        if ("back".equals(name)) action = GLOBAL_ACTION_BACK;
        else if ("home".equals(name)) action = GLOBAL_ACTION_HOME;
        else if ("recents".equals(name)) action = GLOBAL_ACTION_RECENTS;
        else if ("notifications".equals(name)) action = GLOBAL_ACTION_NOTIFICATIONS;
        else if ("enter".equals(name)) { pressEnter(); return; }
        else throw new Exception("Unknown key: " + name + " (back|home|recents|notifications|enter)");
        if (!performGlobalAction(action)) throw new Exception("Global action failed: " + name);
    }

    private void pressEnter() throws Exception {
        AccessibilityNodeInfo focused = findFocusedEditable();
        if (focused == null) throw new Exception("enter: no focused editable field");
        // IME enter action (API 30+); fall back to appending a newline.
        try {
            if (focused.performAction(
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())) return;
        } catch (Exception ignored) {}
        CharSequence cur = focused.getText();
        String next = (cur == null ? "" : cur.toString()) + "\n";
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next);
        if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw new Exception("enter: focused field refused IME enter and newline");
        }
    }

    // ---- typing ---------------------------------------------------------

    AccessibilityNodeInfo findFocusedEditable() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (focused != null && focused.isEditable()) return focused;
        // BFS fallback: any focused+editable node in the tree.
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        int seen = 0;
        while (!queue.isEmpty() && seen < 1000) {
            AccessibilityNodeInfo n = queue.poll();
            seen++;
            if (n.isFocused() && n.isEditable()) return n;
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) queue.add(c);
            }
        }
        return null;
    }

    void typeText(String text) throws Exception {
        AccessibilityNodeInfo focused = findFocusedEditable();
        if (focused == null) throw new Exception("type_text: no focused editable field");
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        if (!focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            throw new Exception("type_text: field refused ACTION_SET_TEXT");
        }
    }

    // ---- UI tree --------------------------------------------------------

    JSONObject uiDump() throws Exception {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new Exception("ui_dump: no active window (accessibility not ready?)");
        int[] count = {0};
        JSONObject tree = nodeToJson(root, 0, count);
        JSONObject out = new JSONObject();
        out.put("tree", tree);
        out.put("nodes", count[0]);
        out.put("truncated", count[0] >= 600);
        return out;
    }

    private JSONObject nodeToJson(AccessibilityNodeInfo node, int depth, int[] count) throws Exception {
        count[0]++;
        JSONObject o = new JSONObject();
        o.put("text", node.getText() == null ? JSONObject.NULL : truncate(node.getText().toString()));
        o.put("content_desc", node.getContentDescription() == null
                ? JSONObject.NULL : truncate(node.getContentDescription().toString()));
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        JSONArray bounds = new JSONArray();
        bounds.put(r.left); bounds.put(r.top); bounds.put(r.right); bounds.put(r.bottom);
        o.put("bounds", bounds);
        o.put("clickable", node.isClickable());
        o.put("editable", node.isEditable());
        o.put("class", node.getClassName() == null ? JSONObject.NULL : node.getClassName().toString());
        o.put("package", node.getPackageName() == null ? JSONObject.NULL : node.getPackageName().toString());
        JSONArray children = new JSONArray();
        if (depth < 30 && count[0] < 600) {
            for (int i = 0; i < node.getChildCount(); i++) {
                if (count[0] >= 600) break;
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) children.put(nodeToJson(child, depth + 1, count));
            }
        }
        o.put("children", children);
        return o;
    }

    private static String truncate(String s) {
        return s.length() > 300 ? s.substring(0, 300) : s;
    }

    // ---- click by text --------------------------------------------------

    JSONObject clickText(String needle) throws Exception {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) throw new Exception("click_text: no active window");
        String want = needle.toLowerCase();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<AccessibilityNodeInfo>();
        queue.add(root);
        AccessibilityNodeInfo match = null;
        int seen = 0;
        while (!queue.isEmpty() && seen < 1500) {
            AccessibilityNodeInfo n = queue.poll();
            seen++;
            if (contains(n.getText(), want) || contains(n.getContentDescription(), want)) {
                match = n;
                break;
            }
            for (int i = 0; i < n.getChildCount(); i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) queue.add(c);
            }
        }
        if (match == null) throw new Exception("click_text: no node matching \"" + needle + "\"");
        AccessibilityNodeInfo target = match;
        while (target != null && !target.isClickable()) target = target.getParent();
        if (target == null) {
            // Not clickable and no clickable ancestor: tap its centre instead.
            Rect r = new Rect();
            match.getBoundsInScreen(r);
            tap(r.centerX(), r.centerY());
        } else if (!target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            Rect r = new Rect();
            target.getBoundsInScreen(r);
            tap(r.centerX(), r.centerY());
        }
        Rect r = new Rect();
        match.getBoundsInScreen(r);
        JSONObject out = new JSONObject();
        out.put("matched_text", match.getText() == null ? JSONObject.NULL : match.getText().toString());
        out.put("matched_desc", match.getContentDescription() == null
                ? JSONObject.NULL : match.getContentDescription().toString());
        JSONArray bounds = new JSONArray();
        bounds.put(r.left); bounds.put(r.top); bounds.put(r.right); bounds.put(r.bottom);
        out.put("bounds", bounds);
        return out;
    }

    private static boolean contains(CharSequence hay, String needleLower) {
        return hay != null && hay.toString().toLowerCase().contains(needleLower);
    }
}
