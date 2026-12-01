package com.local.voiceinput;

import android.accessibilityservice.AccessibilityService;
import android.os.Bundle;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

/**
 * 回填兜底（Chrome 专用）。
 *
 * 背景：Chrome 网页语音搜索走 startActivityForResult(ACTION_RECOGNIZE_SPEECH)，
 * 实测日志 caller=ComponentInfo{com.android.chrome/com.google.android.apps.chrome.Main}，
 * 我们 setResult(RESULT_OK, EXTRA_RESULTS) 也正常执行了，但网页输入框收不到文本
 * —— 结果在 Chrome 侧断了。这里改用无障碍直接对焦点输入框写入，绕开回传链路。
 *
 * 只在调用方是 Chrome 时启用，避免对已经能正常回填的应用（如 SmartTube）造成重复输入。
 *
 * 重试：Chrome 从语音界面切回来、WebView 重新拿到焦点需要时间，实测 2.3 秒一次不够稳，
 * 改成 8 次 × 400ms 的轮询，任一次成功即返回。
 */
public class PasteService extends AccessibilityService {

    private static final String TAG = "VoskPaste";
    private static volatile PasteService instance;

    private static final int ATTEMPTS = 8;
    private static final long INTERVAL_MS = 400;

    /** 无障碍服务是否已连接（用户是否在设置里开启了本服务）。 */
    public static boolean ready() {
        return instance != null;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "accessibility connected");
    }

    @Override
    public void onDestroy() {
        instance = null;
        Log.i(TAG, "accessibility destroyed");
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不需要事件流，只在识别完成后主动写入一次
    }

    @Override
    public void onInterrupt() {
    }

    /**
     * 异步回填：内部起工作线程轮询焦点节点，避免在 UI 线程上 sleep。
     * 结果只体现在日志里（VoskPaste: paste result=...）。
     */
    public static void pasteAsync(final String text) {
        final PasteService s = instance;
        if (s == null) {
            Log.w(TAG, "service not connected (accessibility off?)");
            return;
        }
        if (text == null || text.isEmpty()) return;

        Thread t = new Thread(() -> {
            boolean ok = doPaste(s, text);
            Log.i(TAG, "paste result=" + ok);
        }, "voice-paste");
        t.setDaemon(true);
        t.start();
    }

    private static boolean doPaste(PasteService s, String text) {
        for (int i = 0; i < ATTEMPTS; i++) {
            if (instance == null) {
                Log.w(TAG, "service detached during retry");
                return false;
            }
            AccessibilityNodeInfo focus = findInputFocus(s);
            if (focus == null) {
                Log.w(TAG, "attempt " + i + ": no focused input (window=" + windowPkg(s) + ")");
            } else {
                String cls = String.valueOf(focus.getClassName());
                boolean editable = focus.isEditable();
                Log.i(TAG, "attempt " + i + ": focus cls=" + cls
                        + " editable=" + editable
                        + " pkg=" + focus.getPackageName());
                // ACTION_PASTE 保留输入框原有内容；WebView 的 input 经常不吃，退到 SET_TEXT
                if (tryAction(focus, AccessibilityNodeInfo.ACTION_PASTE, null, "ACTION_PASTE")) {
                    return true;
                }
                if (editable) {
                    Bundle args = new Bundle();
                    args.putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
                    if (tryAction(focus, AccessibilityNodeInfo.ACTION_SET_TEXT, args, "ACTION_SET_TEXT")) {
                        return true;
                    }
                }
            }
            try {
                Thread.sleep(INTERVAL_MS);
            } catch (InterruptedException e) {
                return false;
            }
        }
        Log.w(TAG, "paste failed after " + ATTEMPTS + " attempts");
        return false;
    }

    private static boolean tryAction(AccessibilityNodeInfo node, int action, Bundle args, String name) {
        try {
            boolean ok = args == null ? node.performAction(action) : node.performAction(action, args);
            if (ok) Log.i(TAG, name + " ok");
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, name + " threw: " + t);
            return false;
        }
    }

    private static AccessibilityNodeInfo findInputFocus(PasteService s) {
        AccessibilityNodeInfo focus = null;
        try {
            focus = s.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        } catch (Throwable t) {
            Log.w(TAG, "findFocus failed: " + t);
        }
        if (focus == null) {
            AccessibilityNodeInfo root = null;
            try {
                root = s.getRootInActiveWindow();
            } catch (Throwable t) {
                Log.w(TAG, "getRootInActiveWindow failed: " + t);
            }
            if (root != null) {
                try {
                    focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                } catch (Throwable ignored) {
                }
            }
        }
        return focus;
    }

    private static String windowPkg(PasteService s) {
        try {
            AccessibilityNodeInfo root = s.getRootInActiveWindow();
            return root == null ? "null" : String.valueOf(root.getPackageName());
        } catch (Throwable t) {
            return "err";
        }
    }
}
