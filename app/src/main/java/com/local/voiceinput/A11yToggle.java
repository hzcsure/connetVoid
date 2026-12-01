package com.local.voiceinput;

import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 用 root 链开关无障碍服务。
 *
 * 为什么不用「跳到系统设置页」：这台 MIUI TV 的设置裁掉了无障碍页面，实测
 * <pre>
 *   am start -a android.settings.ACCESSIBILITY_SETTINGS  ->  unable to resolve Intent
 *   am start -a android.settings.SETTINGS                ->  unable to resolve Intent
 * </pre>
 * 所以界面里点「无障碍开关」只会抛 ActivityNotFoundException（用户看到的报错就是这个）。
 * 改走和中继、KeyPaste 同一条路：把 settings put 写进脚本，
 * 经 `service call TvService 4400 s16 s s16 <script>` 以 root 执行。
 *
 * 实测（2026-12-01 17:59）：脚本执行后 `settings get secure enabled_accessibility_services`
 * 立即变成目标值，2 秒内无障碍服务完成绑定（日志出现 VoskPaste: accessibility connected）。
 */
public final class A11yToggle {

    private static final String TAG = "VoskA11y";

    /** 组件名必须与 AndroidManifest 里的注册一致，否则系统绑定不上。 */
    static final String SVC = "com.local.voiceinput/com.local.voiceinput.PasteService";

    private static final File SCRIPT = new File(RelayLauncher.DIR, "a11y_switch.sh");
    private static final File LOG = new File(RelayLauncher.DIR, "a11y.log");

    private A11yToggle() {
    }

    /** 当前是否已开启（以服务是否连上为准，settings 里的值对普通应用读不到）。 */
    public static boolean isOn() {
        return PasteService.ready();
    }

    /**
     * 阻塞式切换，别在主线程调用。返回 true 表示脚本确实被执行过
     * （能否立刻连上服务还要再等一两秒，调用方自行延迟刷新状态）。
     */
    public static boolean set(boolean on) {
        if (!prepare(on)) {
            Log.w(TAG, "无法写入 " + SCRIPT);
            return false;
        }
        String out = RelayLauncher.exec("/system/bin/service", "call", "TvService", "4400",
                "s16", "s", "s16", SCRIPT.getAbsolutePath());
        Log.i(TAG, "service call -> " + (out == null ? "null" : out.trim()));
        if (out == null || !out.contains("Result: Parcel")) {
            Log.w(TAG, "TvService 4400 无返回，无法改动无障碍设置");
            return false;
        }
        // 事务只是投递脚本，misysdiagnose 起来执行还要几百毫秒
        for (int i = 0; i < 25; i++) {
            if (LOG.exists() && LOG.length() > 0) {
                Log.i(TAG, "a11y switch executed: on=" + on);
                return true;
            }
            try {
                Thread.sleep(200L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        Log.w(TAG, "脚本已投递但 5 秒内没有执行痕迹");
        return false;
    }

    private static boolean prepare(boolean on) {
        if (!RelayLauncher.DIR.isDirectory() && !RelayLauncher.DIR.mkdirs()) {
            return false;
        }
        LOG.delete();
        // 关闭时清空服务列表：系统据此解绑，比只写 accessibility_enabled 干净
        String svc = on ? SVC : "";
        String body = "#!/system/bin/sh\n"
                + "export PATH=/system/bin:/vendor/bin\n"
                + "settings put secure enabled_accessibility_services '" + svc + "'\n"
                + "settings put secure accessibility_enabled " + (on ? "1" : "0") + "\n"
                + "echo \"$(date '+%H:%M:%S') on=" + on
                + " svc=[$(settings get secure enabled_accessibility_services)]\" >> "
                + LOG.getAbsolutePath() + "\n";
        try (FileOutputStream fos = new FileOutputStream(SCRIPT)) {
            // 脚本必须 LF 行尾，CRLF 会让 /system/bin/sh 报错
            fos.write(body.getBytes("UTF-8"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "写脚本失败: " + e);
            return false;
        }
    }
}
