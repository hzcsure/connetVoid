package com.local.voiceinput;

import android.content.Context;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * root 中继启动器：把 /sdcard/voice 下的采集脚本交给 TvService 4400 执行。
 *
 * 原理：/system/bin/service call TvService 4400 s16 s s16 <脚本绝对路径>
 *       该事务让 /vendor/bin/misysdiagnose 以 uid=0 执行脚本，从而能用 tinycap
 *       打开 PDM 麦（pcmC0D3c）——普通 App 走 AudioRecord 只能拿到全零。
 *
 * 实测（mulan / Android 9 / SELinux Permissive）：普通应用 UID 直接调用即可成功，
 * 不需要 adb shell 或 root shell；失败时多半是 TvService 被停用或 ROM 收紧了策略。
 */
public final class RelayLauncher {

    private static final String TAG = "RelayLaunch";

    /** 中继工作目录，与 RootRelaySource 保持一致。 */
    public static final File DIR = RootRelaySource.DIR;
    public static final File START_SCRIPT = new File(DIR, "voice_start2.sh");
    public static final File STOP_FILE = new File(DIR, "stop");

    /** 启动前必须就位的脚本（assets/relay 下同名文件）。 */
    private static final String[] SCRIPTS = {
            "voice_start2.sh", "voice-watchdog.sh", "voice-daemon2.sh"
    };
    private static final String ASSET_DIR = "relay";

    /** 判定"在跑"的阈值：daemon 每 20 秒落一段，45 秒没动静就算停了。 */
    private static final long ALIVE_MS = 45000L;
    /** 启动后等待新分段的上限。 */
    private static final long START_WAIT_MS = 30000L;

    private RelayLauncher() {
    }

    public static final class Result {
        public final boolean ok;
        public final String message;

        Result(boolean ok, String message) {
            this.ok = ok;
            this.message = message;
        }
    }

    // ---------- 状态 ----------

    /** 中继是否在跑：最新分段 45 秒内更新过。 */
    public static boolean running() {
        File f = newest();
        return f != null && System.currentTimeMillis() - f.lastModified() < ALIVE_MS;
    }

    /** 最新分段距今年龄（秒）；没有分段时返回 -1。 */
    public static long newestAgeSec() {
        File f = newest();
        return f == null ? -1 : (System.currentTimeMillis() - f.lastModified()) / 1000;
    }

    public static String newestName() {
        File f = newest();
        return f == null ? "无" : f.getName();
    }

    /** 诊断界面用的一行状态。 */
    public static String statusLine() {
        File f = newest();
        if (f == null) {
            return "root 中继：无分段（脚本已备 " + START_SCRIPT.isFile() + "，未启动）";
        }
        long age = newestAgeSec();
        return "root 中继：" + (running() ? "运行中" : "已停止")
                + "  最新=" + f.getName() + "（" + age + " 秒前）"
                + "  段数=" + RootRelaySource.segmentCount();
    }

    /** 读取当前 PDM 增益（需要 root 侧 tinymix，失败返回 -1）。 */
    public static int readGain() {
        String out = exec("/system/bin/tinymix", "-D", "0", "pdm gain");
        if (out == null) {
            return -1;
        }
        // 形如：pdm gain: 32 (dsrange 0->255)
        int i = out.indexOf(':');
        if (i < 0) {
            return -1;
        }
        String tail = out.substring(i + 1).trim();
        int sp = tail.indexOf(' ');
        if (sp > 0) {
            tail = tail.substring(0, sp);
        }
        try {
            return Integer.parseInt(tail.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---------- 启动 / 停止 ----------

    private static final java.util.concurrent.atomic.AtomicBoolean STARTING =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * 非阻塞地"确保中继在跑"：识别服务被调用时顺手拉一把。
     * 本次识别不等它（大不了走 AudioRecord 兜底），下次就有数据了。
     */
    public static void ensureRunningAsync(Context ctx) {
        if (running() || STARTING.get()) {
            return;
        }
        if (!STARTING.compareAndSet(false, true)) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            try {
                Log.i(TAG, "ensureRunningAsync: " + start(app).message);
            } catch (RuntimeException e) {
                Log.w(TAG, "ensureRunningAsync 异常: " + e);
            } finally {
                STARTING.set(false);
            }
        }, "relay-ensure").start();
    }

    /** 启动中继（阻塞，务必在工作线程调用）。 */
    public static Result start(Context ctx) {
        if (!DIR.isDirectory() && !DIR.mkdirs()) {
            return new Result(false, "无法创建目录 " + DIR);
        }
        String prep = ensureScripts(ctx);
        if (prep != null) {
            return new Result(false, prep);
        }

        // 已经有活的中继就不再重复拉起（watchdog 自己是单实例，这里只是省一次事务）
        if (running()) {
            return new Result(true, "中继已在运行（" + newestName() + "）");
        }

        long before = newestIndex();
        String out = exec("/system/bin/service", "call", "TvService", "4400",
                "s16", "s", "s16", START_SCRIPT.getAbsolutePath());
        Log.i(TAG, "service call -> " + out);

        if (out == null) {
            return new Result(false, "无法执行 /system/bin/service（本机异常）");
        }
        if (!out.contains("Result: Parcel")) {
            return new Result(false, "TvService 4400 调用无返回：" + out.trim()
                    + "\n可能该服务被停用（需 com.xiaomi.tvservice 启用）");
        }

        long deadline = System.currentTimeMillis() + START_WAIT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (newestIndex() > before) {
                int gain = readGain();
                return new Result(true, "中继已启动：" + newestName()
                        + "  pdm gain=" + (gain < 0 ? "未知" : String.valueOf(gain)));
            }
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return new Result(false, "已发出启动事务，但 " + (START_WAIT_MS / 1000)
                + " 秒内没有新分段。\n可查 " + new File(DIR, "daemon.log")
                + "（常见原因：PDM 麦未被 wakeupservice 供电 / tinycap 打不开 pcm3c）");
    }

    /**
     * 请求停止：写 stop 文件，watchdog 与 daemon 在下一轮循环退出。
     * 不需要 root，写入失败时返回 false。
     */
    public static boolean stop() {
        try (FileOutputStream fos = new FileOutputStream(STOP_FILE)) {
            fos.write("stop\n".getBytes("UTF-8"));
            return true;
        } catch (IOException e) {
            Log.w(TAG, "写 stop 失败: " + e);
            return false;
        }
    }

    // ---------- 脚本就位 ----------

    /**
     * 把 assets/relay 下的脚本写到 /sdcard/voice。
     * 已存在且大小一致就跳过（不覆盖用户手改的版本）。
     *
     * @return null 表示就位；否则是错误说明
     */
    private static String ensureScripts(Context ctx) {
        for (String name : SCRIPTS) {
            File dst = new File(DIR, name);
            byte[] asset = readAsset(ctx, name);
            if (asset == null) {
                return "APK 内缺少 assets/" + ASSET_DIR + "/" + name;
            }
            if (dst.isFile() && dst.length() == asset.length) {
                continue;                       // 大小一致，视为已就位
            }
            try (FileOutputStream fos = new FileOutputStream(dst)) {
                fos.write(asset);
            } catch (IOException e) {
                return "写入 " + dst + " 失败：" + e.getMessage()
                        + "\n（检查是否已授予「存储」权限）";
            }
            Log.i(TAG, "已写入 " + dst + " (" + asset.length + " B)");
        }
        return null;
    }

    private static byte[] readAsset(Context ctx, String name) {
        String path = ASSET_DIR + "/" + name;
        try (InputStream in = ctx.getAssets().open(path)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        } catch (IOException e) {
            Log.w(TAG, "读 assets/" + path + " 失败: " + e);
            return null;
        }
    }

    // ---------- 工具 ----------

    private static File newest() {
        File[] fs = DIR.listFiles((d, name) -> name.startsWith("seg_") && name.endsWith(".wav"));
        if (fs == null || fs.length == 0) {
            return null;
        }
        File best = null;
        long bestIdx = -1;
        for (File f : fs) {
            long idx = parseIndex(f);
            if (idx > bestIdx) {
                bestIdx = idx;
                best = f;
            }
        }
        return best;
    }

    private static long newestIndex() {
        File f = newest();
        return f == null ? -1 : parseIndex(f);
    }

    /** seg_8011.wav -> 8011；解析失败返回 -1。 */
    private static long parseIndex(File f) {
        String n = f.getName();
        int s = n.indexOf('_');
        int e = n.lastIndexOf('.');
        if (s < 0 || e <= s) {
            return -1;
        }
        try {
            return Long.parseLong(n.substring(s + 1, e));
        } catch (NumberFormatException ex) {
            return -1;
        }
    }

    /** 执行命令并返回合并后的输出；进程起不来返回 null。 */
    private static String exec(String... cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = p.getInputStream().read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (bos.size() > 64 * 1024) {
                    break;
                }
            }
            p.waitFor();
            return new String(bos.toByteArray(), "UTF-8");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, String.format(Locale.US, "exec 失败: %s", e.toString()));
            return null;
        } finally {
            if (p != null) {
                p.destroy();
            }
        }
    }
}
