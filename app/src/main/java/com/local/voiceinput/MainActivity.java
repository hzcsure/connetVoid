package com.local.voiceinput;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;
import android.util.Log;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/** 诊断界面：确认权限、模型、以及系统是否能发现本服务。 */
public class MainActivity extends Activity {

    private static final String TAG = "MainDiag";
    private static final int REQ_AUDIO = 1001;
    private static final int REQ_VOICE = 1002;

    private static final String PREFS = "voice";
    private static final String KEY_HOTKEY = "hotkey_on";

    private TextView status;
    private Button relayBtn;
    private Button a11yBtn;
    private Button hotkeyBtn;
    private boolean relayBusy;
    private boolean a11yBusy;
    private boolean hotkeyBusy;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean modelReady = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad / 2, pad, pad / 2);

        TextView title = new TextView(this);
        title.setText("本地语音识别服务");
        title.setTextSize(20f);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(14f);
        status.setPadding(0, pad / 3, 0, pad / 3);
        root.addView(status);

        // 按钮统一两列：单列 7 个按钮在 1080p 电视上要滚很久，两列一屏能放下；
        // 两列铺不满时补一个空白占位，保证左右对齐
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        grid.setPadding(0, pad / 4, 0, 0);
        root.addView(grid);

        relayBtn = btn("5 中继：关", this::toggleRelay);
        a11yBtn = btn("6 无障碍：关", this::toggleA11y);
        hotkeyBtn = btn("7 热键：关", this::toggleHotkey);

        addGrid(grid,
                btn("1 麦克风权限", this::requestAudioPermission),
                btn("2 解压模型", this::prepareModel),
                btn("3 自检识别", this::selfTest),
                btn("4 语音录入", this::launchVoiceSearch),
                relayBtn,
                a11yBtn,
                hotkeyBtn);
        // 刷新是全局操作，单独占满一行
        addFullRow(grid, btn("8 刷新状态", this::refreshStatus));

        TextView legend = new TextView(this);
        legend.setTextSize(12f);
        legend.setPadding(0, pad / 4, 0, 0);
        legend.setText("4 = 点麦克风；5 = PDM 中继开关；6 = Chrome 回填用的无障碍；"
                + "7 = 长按方向下 1.2 秒唤起语音（全局）");
        root.addView(legend);

        // 状态行较长，小分辨率机型仍可能溢出，套一层 ScrollView
        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        refreshStatus();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestAudioPermission();
        }
        autoStartRelay();
        autoStartHotkey();
    }

    /** 诊断行之外的临时提示（启动结果等），refreshStatus 时一并显示。 */
    private String relayNote = "";

    /**
     * 进界面顺手把中继拉起来：已经跑着就跳过，避免无谓的 binder 事务。
     * 走后台线程，因为要等新分段落地（最长 30 秒）。
     */
    private void autoStartRelay() {
        if (RelayLauncher.running()) {
            relayNote = "中继已在运行（" + RelayLauncher.newestName() + "），无需重复启动";
            refreshStatus();
            return;
        }
        // 用户刚在 App 里按过"停止"：stop 文件还在，尊重这个意图，不乱拉起
        if (RelayLauncher.STOP_FILE.isFile()) {
            relayNote = "上次手动停止过（" + RelayLauncher.STOP_FILE + " 仍在），已跳过自动启动；"
                    + "需要时按「5 中继」重新启动";
            refreshStatus();
            return;
        }
        relayNote = "自动启动中继…";
        refreshStatus();
        new Thread(() -> {
            final RelayLauncher.Result r = RelayLauncher.start(this);
            main.post(() -> {
                relayNote = (r.ok ? "✅ " : "⚠️ ") + r.message;
                refreshStatus();
            });
        }, "relay-autostart").start();
    }

    private void toggleRelay() {
        if (relayBusy) {
            Log.i(TAG, "relay toggle ignored (busy)");
            return;
        }
        relayBusy = true;
        relayBtn.setEnabled(false);
        // 已请求停止（stop 文件在）但分段还没停更新时，算"未运行"，
        // 此时再点一次就是重新拉起，start 脚本会自己清掉 stop 文件
        final boolean running = RelayLauncher.running() && !RelayLauncher.STOP_FILE.isFile();
        relayNote = running ? "正在停止中继…" : "正在启动中继（等首个分段，最多 30 秒）…";
        refreshStatus();
        new Thread(() -> {
            if (running) {
                final boolean ok = RelayLauncher.stop();
                main.post(() -> {
                    relayNote = ok ? "已请求停止：本段录完即退出（≤20 秒）"
                            : "写 stop 文件失败（检查存储权限）";
                    relayBusy = false;
                    relayBtn.setEnabled(true);
                    refreshStatus();
                    // 进程退出 + 45 秒无新分段才算真正停，两次刷新覆盖这个窗口
                    main.postDelayed(this::refreshStatus, 22000L);
                    main.postDelayed(this::refreshStatus, 50000L);
                });
            } else {
                final RelayLauncher.Result r = RelayLauncher.start(this);
                main.post(() -> {
                    relayNote = (r.ok ? "✅ " : "⚠️ ") + r.message;
                    relayBusy = false;
                    relayBtn.setEnabled(true);
                    refreshStatus();
                });
            }
        }, "relay-toggle").start();
    }

    /** 中继按钮文字：开启中 / 停止中 / 关。 */
    private String relayLabel() {
        if (!RelayLauncher.running()) {
            return "5 中继：关";
        }
        return RelayLauncher.STOP_FILE.isFile() ? "5 中继：停止中" : "5 中继：开";
    }

    private void requestAudioPermission() {
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.RECORD_AUDIO);
        }
        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        // 中继脚本要写到 /sdcard/voice（assets 自带一份，缺失时自动补齐）
        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (need.isEmpty()) {
            refreshStatus();
        } else {
            requestPermissions(need.toArray(new String[0]), REQ_AUDIO);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        refreshStatus();
    }

    private void prepareModel() {
        status.setText("正在解压模型…");
        new Thread(() -> {
            final File dir = ModelInstaller.ensureModel(this);
            modelReady = dir != null;
            main.post(this::refreshStatus);
        }).start();
    }

    private void selfTest() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            status.setText("系统仍未发现识别服务，请先确认已安装并设置了默认识别服务");
            return;
        }
        status.setText("开始录音，请说话…");
        SpeechRecognizer sr = SpeechRecognizer.createSpeechRecognizer(this);
        sr.setRecognitionListener(new android.speech.RecognitionListener() {
            @Override public void onReadyForSpeech(Bundle params) {
                main.post(() -> status.setText("正在听…请说一句话"));
            }
            @Override public void onBeginningOfSpeech() { }
            @Override public void onRmsChanged(float rmsdB) { }
            @Override public void onBufferReceived(byte[] buffer) { }
            @Override public void onEndOfSpeech() { }
            @Override public void onError(int error) {
                main.post(() -> status.setText("识别失败，错误码：" + error
                        + "\n（6=一直没听到声音，7=听到但没识别出，3=音频错误，9=无权限）"));
                sr.destroy();
            }
            @Override public void onResults(Bundle results) {
                java.util.ArrayList<String> list =
                        results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                String text = (list == null || list.isEmpty()) ? "" : list.get(0);
                main.post(() -> status.setText("识别成功：" + text));
                sr.destroy();
            }
            @Override public void onPartialResults(Bundle partialResults) {
                java.util.ArrayList<String> list =
                        partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                if (list != null && !list.isEmpty()) {
                    main.post(() -> status.setText("听到：" + list.get(0)));
                }
            }
            @Override public void onEvent(int eventType, Bundle params) { }
        });
        android.content.Intent i = new android.content.Intent(
                android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        sr.startListening(i);
    }

    /** 模拟 SmartTube：走 android.speech.action.RECOGNIZE_SPEECH 这一路。 */
    private void launchVoiceSearch() {
        android.content.Intent i = new android.content.Intent(
                android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "zh-CN");
        i.putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(android.speech.RecognizerIntent.EXTRA_PROMPT, "请说出要搜索的内容");
        try {
            startActivityForResult(i, REQ_VOICE);
        } catch (android.content.ActivityNotFoundException e) {
            status.setText("没有界面应答 RECOGNIZE_SPEECH（本机异常）");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        if (requestCode != REQ_VOICE) {
            super.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (resultCode == RESULT_OK && data != null) {
            java.util.ArrayList<String> list =
                    data.getStringArrayListExtra(android.speech.RecognizerIntent.EXTRA_RESULTS);
            String text = (list == null || list.isEmpty()) ? "" : list.get(0);
            status.setText("语音录入返回：" + text);
        } else {
            status.setText("语音录入被取消或失败");
        }
    }

    /** 统一样式的按钮：电视上默认全大写且字号偏小，这里显式改掉。 */
    private Button btn(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(15f);
        b.setAllCaps(false);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setOnClickListener(v -> action.run());
        return b;
    }

    /** 固定行高（px）：默认 48dp 的 minHeight 会把按钮行撑出屏。 */
    private int rowHeight() {
        return (int) (42 * getResources().getDisplayMetrics().density);
    }

    /**
     * 按两列铺按钮；按钮个数是单数时最后一个格子放空白占位，
     * 保证每行左右等宽、上下对齐。以后加按钮只管往这里传，不用管奇偶。
     */
    private void addGrid(LinearLayout parent, Button... cells) {
        for (int i = 0; i < cells.length; i += 2) {
            Button left = cells[i];
            Button right = (i + 1 < cells.length) ? cells[i + 1] : null;
            addRow(parent, left, right);
        }
    }

    /** 整行一个按钮（用于按 8 刷新状态这类全局操作）。 */
    private void addFullRow(LinearLayout parent, Button b) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(b, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, rowHeight()));
    }

    /** 两个按钮等宽并排；right 传 null 时右侧补空白占位（保持左按钮只有半行宽）。 */
    private void addRow(LinearLayout parent, Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        parent.addView(row, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(left, new LinearLayout.LayoutParams(0, rowHeight(), 1f));
        if (right != null) {
            row.addView(right, new LinearLayout.LayoutParams(0, rowHeight(), 1f));
        } else {
            android.view.View blank = new android.view.View(this);
            blank.setVisibility(android.view.View.INVISIBLE);
            row.addView(blank, new LinearLayout.LayoutParams(0, rowHeight(), 1f));
        }
    }

    /**
     * 切换无障碍回填。
     *
     * 原来这里跳 android.settings.ACCESSIBILITY_SETTINGS，但这台 MIUI TV 的设置里
     * 没有无障碍页面（resolve-activity 返回 No activity found），点了必然抛
     * ActivityNotFoundException 并弹「打不开无障碍设置」。改成走 root 链直接改
     * secure settings，见 A11yToggle。
     */
    private void toggleA11y() {
        // 电视遥控/触摸注入一次按压有时会派发两次点击（实测开完立刻又关），
        // 用一个较长的忙窗口挡住重复触发
        if (a11yBusy) {
            Log.i(TAG, "a11y toggle ignored (busy)");
            return;
        }
        a11yBusy = true;
        final boolean turnOn = !PasteService.ready();
        a11yBtn.setEnabled(false);
        relayNote = turnOn ? "正在开启无障碍回填（root 链）…" : "正在关闭无障碍回填…";
        refreshStatus();
        new Thread(() -> {
            final boolean ok = A11yToggle.set(turnOn);
            // 脚本执行完到系统绑上服务还要一两秒，刷新两次以拿到真实状态
            main.postDelayed(() -> {
                a11yBtn.setEnabled(true);
                relayNote = ok
                        ? ("无障碍回填已" + (turnOn ? "开启" : "关闭"))
                        : "切换失败：root 链不可用（看 VoskA11y 日志）";
                refreshStatus();
            }, 2200L);
            main.postDelayed(this::refreshStatus, 5000L);
            main.postDelayed(() -> {
                a11yBusy = false;
                refreshStatus();
            }, 3500L);
        }, "a11y-toggle").start();
    }

    /**
     * 全局热键开关：长按方向下键唤起语音录入。
     *
     * 不能用「确认+下」——实测这台电视的确认/返回键不产生 evdev 事件，
     * 被小米 input HAL 直接吞掉，见 HotkeyLauncher 的注释。
     */
    private void toggleHotkey() {
        if (hotkeyBusy) {
            Log.i(TAG, "hotkey toggle ignored (busy)");
            return;
        }
        hotkeyBusy = true;
        final boolean turnOn = !hotkeyOn();
        hotkeyBtn.setEnabled(false);
        relayNote = turnOn ? "正在启动全局热键…" : "正在停止全局热键…";
        refreshStatus();
        new Thread(() -> {
            final boolean ok = turnOn ? HotkeyLauncher.start().ok : HotkeyLauncher.stop();
            main.postDelayed(() -> {
                hotkeyBtn.setEnabled(true);
                hotkeyBusy = false;
                if (ok) {
                    setHotkeyOn(turnOn);
                    relayNote = turnOn
                            ? "全局热键已开启：任意界面长按方向下 1.2 秒唤起语音"
                            : "全局热键已关闭";
                } else {
                    relayNote = "热键切换失败：root 链不可用（看 VoskHotkey 日志）";
                }
                refreshStatus();
            }, turnOn ? 1500L : 800L);
        }, "hotkey-toggle").start();
    }

    /** 默认开启：用户要的就是这个能力，关掉后下次进界面也不会自动拉起。 */
    private boolean hotkeyOn() {
        return getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_HOTKEY, true);
    }

    private void setHotkeyOn(boolean on) {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_HOTKEY, on).apply();
    }

    /** 进界面时按开关状态拉起监听进程；已在跑时 start 脚本会自己跳过。 */
    private void autoStartHotkey() {
        if (!hotkeyOn()) {
            return;
        }
        new Thread(() -> {
            HotkeyLauncher.Result r = HotkeyLauncher.start();
            Log.i(TAG, "hotkey autostart: " + r.message);
        }, "hotkey-autostart").start();
    }

    private void refreshStatus() {
        StringBuilder sb = new StringBuilder();

        boolean perm = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        sb.append("麦克风权限：").append(perm ? "已授予" : "未授予").append('\n');

        File dir = new File(getFilesDir(), "vosk-model");
        modelReady = new File(dir, ".extracted").exists();
        sb.append("本地兜底模型：").append(modelReady ? "就绪" : "未解压（仅断网兜底用）").append('\n');

        boolean cloud = CloudAsr.available();
        sb.append("在线识别：").append(cloud ? "已配置 " + CloudAsr.keyHint() : "未配置（只走本地）")
                .append(cloud ? "（SenseVoice，优先使用）" : "（把 key 放到 " + CloudAsr.KEY_FILE + "）")
                .append('\n');

        boolean available = SpeechRecognizer.isRecognitionAvailable(this);
        sb.append("系统可发现本服务：").append(available ? "是" : "否").append('\n');

        int handlers = getPackageManager().queryIntentActivities(
                new android.content.Intent(
                        android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH), 0).size();
        sb.append("应答 RECOGNIZE_SPEECH 的界面：").append(handlers).append(" 个")
                .append(handlers > 0 ? "（点麦克风会有录入界面）" : "（点麦克风不会有反应）")
                .append('\n');

        int segs = RootRelaySource.segmentCount();
        long size = RootRelaySource.newestSize();
        boolean relay = RootRelaySource.available();
        long age = RelayLauncher.newestAgeSec();
        sb.append("root 中继：").append(relay ? (RelayLauncher.running() ? "运行中" : "已停止") : "无（未启动采集）")
                .append("  段数=").append(segs)
                .append("  最新=").append(size / 1024).append("KB")
                .append(age >= 0 ? "（" + age + " 秒前）" : "")
                .append('\n');
        sb.append("录音来源：").append(relay ? "root 中继（PDM 麦克风）" : "系统 AudioRecord")
                .append('\n');

        sb.append("无障碍回填：").append(PasteService.ready() ? "已就绪（Chrome 结果会自动粘回）" : "未开启")
                .append('\n');

        sb.append("全局热键：").append(hotkeyOn() ? "开 —— 长按方向下 1.2 秒唤起语音" : "关")
                .append('\n');

        if (relayNote != null && !relayNote.isEmpty()) {
            sb.append("\n").append(relayNote);
        }

        status.setText(sb.toString());
        if (relayBtn != null && !relayBusy) {
            relayBtn.setText(relayLabel());
        }
        if (a11yBtn != null) {
            a11yBtn.setText(PasteService.ready() ? "6 无障碍：开" : "6 无障碍：关");
        }
        if (hotkeyBtn != null) {
            hotkeyBtn.setText(hotkeyOn() ? "7 热键：开" : "7 热键：关");
        }

        Log.i(TAG, sb.toString().replace('\n', ' '));
    }
}
