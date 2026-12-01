package com.local.voiceinput;

import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/**
 * 方向下键「长按」拉起语音录入界面（全局生效，不依赖任何应用）。
 *
 * 为什么不是「确认+下」组合：2026-12-01 18:19 用 root 域抓了 10 分钟 evdev，
 * 这台电视的遥控器挂在 /dev/input/event0 (aml_keypad)，方向键有标准事件：
 * <pre>
 *   [event0] EV_KEY KEY_DOWN  DOWN / UP
 *   [event0] EV_KEY KEY_UP    DOWN / UP
 *   [event0] EV_KEY KEY_LEFT  DOWN / UP
 *   [event0] EV_KEY KEY_RIGHT DOWN / UP
 * </pre>
 * 但「确认」「返回」两个键一条事件都没有 —— 被小米 input HAL 直接转发，
 * 不经过输入子系统，所以任何基于 evdev 的组合键都收不到确认键。
 * 只能用方向下键单独触发，并且必须长按（默认 1.2 秒），否则普通导航就弹窗。
 *
 * 实现要点：监听进程用 `getevent -lt -c 1` 逐条读。
 * 不能像脚本那样 `getevent > log &` 然后 cat —— 重定向到文件时 stdio 是全缓冲，
 * 进程被 kill 时缓冲区连同事件一起丢掉（前几轮抓不到数据的真正原因）。
 */
public final class HotkeyLauncher {

    private static final String TAG = "VoskHotkey";

    private static final File DAEMON = new File(RelayLauncher.DIR, "hotkey_daemon.sh");
    private static final File START = new File(RelayLauncher.DIR, "hotkey_start.sh");
    private static final File STOP = new File(RelayLauncher.DIR, "hotkey_stop.sh");
    private static final File LOG = new File(RelayLauncher.DIR, "hotkey.log");

    /** 长按阈值，单位百分之一秒；可用 HOTKEY_HOLD_CS 覆盖。 */
    private static final String HOLD = "120";

    private HotkeyLauncher() {
    }

    /**
     * 常驻监听进程。一个按键会拆成 KEY DOWN / SYN / KEY UP / SYN 四条，
     * 所以 -c 1 是每读一条就正常退出（顺便 flush），循环不额外占 CPU。
     */
    private static final String DAEMON_BODY =
            "#!/system/bin/sh\n"
            + "export PATH=/system/bin:/vendor/bin\n"
            + "D=/sdcard/voice\n"
            + "L=$D/hotkey.log\n"
            + "DEV=${HOTKEY_DEV:-/dev/input/event0}\n"
            + "ACT=com.local.voiceinput/.VoiceSearchActivity\n"
            + "HOLD_CS=${HOTKEY_HOLD_CS:-" + HOLD + "}\n"
            + "COOL_CS=${HOTKEY_COOL_CS:-300}\n"
            + "echo \"$(date '+%H:%M:%S') daemon up dev=$DEV hold=${HOLD_CS}cs\" >> $L\n"
            + "now_cs() {\n"
            + "  read -r u _ < /proc/uptime\n"
            + "  echo $(( ${u%%.*} * 100 + ${u#*.} ))\n"
            + "}\n"
            + "T0=0\n"
            + "LAST=0\n"
            + "while :; do\n"
            + "  out=$(getevent -lt -c 1 \"$DEV\" 2>/dev/null)\n"
            + "  if [ -z \"$out\" ]; then sleep 0.3; continue; fi\n"
            + "  case \"$out\" in\n"
            + "    *KEY_DOWN*DOWN*) T0=$(now_cs) ;;\n"
            + "    *KEY_DOWN*UP*)\n"
            + "      [ \"$T0\" -gt 0 ] || continue\n"
            + "      N=$(now_cs); DT=$(( N - T0 )); T0=0\n"
            + "      [ \"$DT\" -lt \"$HOLD_CS\" ] && continue\n"
            + "      [ $(( N - LAST )) -lt \"$COOL_CS\" ] && continue\n"
            + "      LAST=$N\n"
            + "      echo \"$(date '+%H:%M:%S') hold ${DT}cs -> launch\" >> $L\n"
            + "      am start -n \"$ACT\" --ez global true >> $L 2>&1\n"
            + "      ;;\n"
            + "  esac\n"
            + "done\n";

    /**
     * 幂等启动：先扫 /proc/*&#47;cmdline 判断是否已在跑。
     * 不能用 `ps -A | grep`，Android 的 ps 只输出进程名（sh），拿不到命令行。
     */
    private static final String START_BODY =
            "#!/system/bin/sh\n"
            + "export PATH=/system/bin:/vendor/bin\n"
            + "D=/sdcard/voice\n"
            + "L=$D/hotkey.log\n"
            + "for p in /proc/[0-9]*; do\n"
            + "  c=$(cat $p/cmdline 2>/dev/null)\n"
            + "  case \"$c\" in\n"
            + "    *hotkey_daemon.sh*) echo \"$(date '+%H:%M:%S') already running\" >> $L; exit 0 ;;\n"
            + "  esac\n"
            + "done\n"
            + "setsid /system/bin/sh $D/hotkey_daemon.sh >/dev/null 2>&1 &\n"
            + "echo \"$(date '+%H:%M:%S') started\" >> $L\n";

    private static final String STOP_BODY =
            "#!/system/bin/sh\n"
            + "export PATH=/system/bin:/vendor/bin\n"
            + "pkill -f hotkey_daemon 2>/dev/null\n"
            + "echo \"$(date '+%H:%M:%S') stopped\" >> /sdcard/voice/hotkey.log\n"
            + "exit 0\n";

    public static final class Result {
        public final boolean ok;
        public final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    /** 启动（已在跑则直接返回成功）。阻塞，调用方放后台线程。 */
    public static Result start() {
        long before = LOG.length();
        if (!write(DAEMON, DAEMON_BODY) || !write(START, START_BODY)) {
            return new Result(false, "写热键脚本失败（检查存储权限）");
        }
        String out = RelayLauncher.exec("/system/bin/service", "call", "TvService", "4400",
                "s16", "s", "s16", START.getAbsolutePath());
        Log.i(TAG, "start -> " + (out == null ? "null" : out.trim()));
        if (out == null || !out.contains("Result: Parcel")) {
            return new Result(false, "TvService 4400 无返回，热键无法启动");
        }
        // 等脚本把痕迹写进日志，好判断是「已在跑」还是「刚启动」
        for (int i = 0; i < 20; i++) {
            if (LOG.length() > before) break;
            if (!sleep(200)) return new Result(false, "被中断");
        }
        String tail = tail(LOG, 600);
        if (tail.contains("already running")) {
            return new Result(true, "热键已在运行（长按方向下 1.2 秒）");
        }
        if (tail.contains("daemon up")) {
            return new Result(true, "热键已启动（长按方向下 1.2 秒唤起语音）");
        }
        return new Result(true, "启动脚本已投递，稍后看日志确认");
    }

    /** 停止。阻塞，调用方放后台线程。 */
    public static boolean stop() {
        if (!write(STOP, STOP_BODY)) {
            return false;
        }
        String out = RelayLauncher.exec("/system/bin/service", "call", "TvService", "4400",
                "s16", "s", "s16", STOP.getAbsolutePath());
        Log.i(TAG, "stop -> " + (out == null ? "null" : out.trim()));
        return out != null && out.contains("Result: Parcel");
    }

    private static boolean write(File f, String body) {
        if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) {
            return false;
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            // 必须 LF 行尾，CRLF 会让 /system/bin/sh 报 syntax error
            fos.write(body.getBytes("UTF-8"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "写 " + f.getName() + " 失败: " + e);
            return false;
        }
    }

    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 只取文件尾部，避免日志变长后整份读进来。 */
    private static String tail(File f, int max) {
        if (!f.isFile()) return "";
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            String all = bos.toString("UTF-8");
            return all.length() <= max ? all : all.substring(all.length() - max);
        } catch (IOException e) {
            return "";
        }
    }
}
