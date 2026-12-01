package com.local.voiceinput;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 用 root 链注入 KEYCODE_PASTE(279) 完成回填，不依赖无障碍权限。
 *
 * 实测（2026-12-01 17:07）：Chrome omnibox 聚焦时，通过
 * `service call TvService 4400 s16 s s16 <script>` 以 root 执行
 * `input keyevent 279`，剪贴板里的中文能正确粘进输入框。
 *
 * 之所以走 root 而不是无障碍：无障碍开关会被系统/重装清掉，且需要用户手动授权；
 * 而 TvService 4400 这条链在电视上一直是可用的（中继就用它）。
 */
public final class KeyPaste {

    private static final String TAG = "VoskKeyPaste";
    private static final File SCRIPT = new File(RelayLauncher.DIR, "paste_key.sh");
    private static final File LOG = new File(RelayLauncher.DIR, "paste.log");

    private static final String BODY =
            "#!/system/bin/sh\n"
            + "export PATH=/system/bin:/vendor/bin\n"
            + "echo \"$(date '+%H:%M:%S') input 279\" >> " + LOG.getAbsolutePath() + "\n"
            + "input keyevent 279\n"
            + "echo \"$(date '+%H:%M:%S') done rc=$?\" >> " + LOG.getAbsolutePath() + "\n";

    private KeyPaste() {
    }

    /** 异步注入；注入不成功（比如 TvService 被停用）时回调 onFail，让调用方换别的路子。 */
    public static void injectAsync(final Runnable onFail) {
        Thread t = new Thread(() -> {
            if (!inject() && onFail != null) {
                onFail.run();
            }
        }, "voice-keypaste");
        t.setDaemon(true);
        t.start();
    }

    public static boolean inject() {
        if (!prepare()) {
            Log.w(TAG, "无法写入 " + SCRIPT);
            return false;
        }
        String out = RelayLauncher.exec("/system/bin/service", "call", "TvService", "4400",
                "s16", "s", "s16", SCRIPT.getAbsolutePath());
        Log.i(TAG, "service call -> " + (out == null ? "null" : out.trim()));
        if (out == null || !out.contains("Result: Parcel")) {
            Log.w(TAG, "TvService 4400 无返回，root 注入不可用");
            return false;
        }
        // 事务只是把脚本投递过去，真正执行要等 misysdiagnose 起来
        for (int i = 0; i < 20; i++) {
            if (LOG.exists() && LOG.length() > 0) {
                Log.i(TAG, "root paste executed");
                return true;
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        Log.w(TAG, "脚本已投递但 4 秒内没有执行痕迹");
        return false;
    }

    private static boolean prepare() {
        if (!RelayLauncher.DIR.isDirectory() && !RelayLauncher.DIR.mkdirs()) {
            return false;
        }
        // 每次启动前清掉旧痕迹，才能用 paste.log 判断这一轮有没有执行
        LOG.delete();
        try (FileOutputStream fos = new FileOutputStream(SCRIPT)) {
            fos.write(BODY.getBytes("UTF-8"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "写脚本失败: " + e);
            return false;
        }
    }
}
