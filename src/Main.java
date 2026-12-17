package org.telesip.probe;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telecom.PhoneAccount;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

public class Main extends Activity {
    static final Handler ui = new Handler(Looper.getMainLooper());
    static final String REPORT_VERSION = "2";
    static final String PROBE_VERSION = "1.1";
    static final int MAX_EVENT_CHARS = 64_000;
    static Runnable changed;
    TelecomManager tm;
    TextView status, events;
    LinearLayout panel;
    Runnable pending;

    static PhoneAccountHandle handle(Context c, String id) {
        return new PhoneAccountHandle(new ComponentName(c, Calls.class), id);
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences("probe", MODE_PRIVATE);
    }

    static String history(Context c) {
        return prefs(c).getString("events", "");
    }

    static void log(Context c, String event) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final Context app = c.getApplicationContext();
            ui.post(() -> log(app, event));
            return;
        }
        String line = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date())
            + " " + event;
        android.util.Log.i("TelecomProbe", line);
        Context app = c.getApplicationContext();
        String all = line + "\n" + history(app);
        String marker = "\n[更早事件已截断]";
        if (all.length() > MAX_EVENT_CHARS) {
            all = all.substring(0, MAX_EVENT_CHARS - marker.length()) + marker;
        }
        prefs(app).edit().putString("events", all).apply();
        if (changed != null) changed.run();
    }

    int dp(int n) {
        return Math.round(n * getResources().getDisplayMetrics().density);
    }

    TextView label(String text, int size) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(0xff163448);
        v.setPadding(dp(5), dp(6), dp(5), dp(6));
        panel.addView(v);
        return v;
    }

    LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        panel.addView(r);
        return r;
    }

    void button(LinearLayout r, String title, Runnable action) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextSize(14);
        b.setTextColor(Color.WHITE);
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xff006b65));
        b.setOnClickListener(v -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                log(this, title + " " + e);
            }
            refresh();
        });
        r.addView(b, new LinearLayout.LayoutParams(0, -2, 1));
    }

    public void onCreate(Bundle state) {
        super.onCreate(state);
        tm = getSystemService(TelecomManager.class);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xfff2f7f9);
        scroll.setOnApplyWindowInsetsListener((v, i) -> {
            Insets s = i.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(s.left, s.top, s.right, s.bottom);
            return i;
        });
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(12), dp(8), dp(12), dp(16));
        scroll.addView(panel);
        setContentView(scroll);

        label("TelecomProbe " + PROBE_VERSION + "  /  双线路视频测试", 23)
            .setTypeface(Typeface.DEFAULT_BOLD);
        label("本地模拟，无语音、无摄像头、无网络。A=语音+视频，B=仅语音。"
            + "视频为 EGL 彩条和 H.264 本地回环；可能响铃、占用系统通话并写入记录。", 14);
        status = label("", 13);

        LinearLayout setup = row();
        button(setup, "注册 A + B", () -> accounts(true));
        button(setup, "启用线路 ↗", this::settings);
        button(setup, "刷新", () -> {
            if (checkSelfPermission(android.Manifest.permission.READ_PHONE_NUMBERS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.READ_PHONE_NUMBERS}, 2);
            } else {
                log(this, report());
            }
        });

        label("语音与基础", 16);
        for (ProbeLines.Line line : ProbeLines.ALL) {
            LinearLayout r = row();
            button(r, line.id + " 来电", () -> incoming(line.id, VideoProfile.STATE_AUDIO_ONLY));
            button(r, line.id + " 10秒后来电", () -> delay(line.id, VideoProfile.STATE_AUDIO_ONLY));
            button(r, line.id + " 呼出 SIP", () -> outgoing(line.id, VideoProfile.STATE_AUDIO_ONLY));
        }

        label("A · 语音 + 视频（合成画面，无摄像头）", 16);
        LinearLayout av1 = row();
        button(av1, "A 视频来电", () -> incoming("A", VideoProfile.STATE_BIDIRECTIONAL));
        button(av1, "A 10秒视频来电", () -> delay("A", VideoProfile.STATE_BIDIRECTIONAL));
        LinearLayout av2 = row();
        button(av2, "A 视频呼出", () -> outgoing("A", VideoProfile.STATE_BIDIRECTIONAL));
        button(av2, "记录活动会话", () -> log(this, Calls.summary()));

        label("A 活动通话：升级 / 降级", 15);
        label("InCallUI 在前台时可用 adb 广播：remote_upgrade / remote_downgrade / "
            + "direct_upgrade / direct_downgrade", 12);
        LinearLayout remote = row();
        button(remote, "模拟远端升视频", () -> command("remote_upgrade"));
        button(remote, "模拟远端降语音", () -> command("remote_downgrade"));
        LinearLayout direct = row();
        button(direct, "直接升视频(诊断)", () -> command("direct_upgrade"));
        button(direct, "直接降语音(诊断)", () -> command("direct_downgrade"));

        label("B · 仅语音负向验证", 15);
        LinearLayout negative = row();
        button(negative, "B 视频呼出(负向)", () -> outgoing("B", VideoProfile.STATE_BIDIRECTIONAL));
        button(negative, "B 视频来电(负向)", () -> incoming("B", VideoProfile.STATE_BIDIRECTIONAL));

        LinearLayout clear = row();
        button(clear, "取消定时 / 结束模拟", this::stop);
        button(clear, "移除线路", () -> {
            stop();
            accounts(false);
        });

        LinearLayout logs = row();
        button(logs, "复制报告", () -> {
            getSystemService(ClipboardManager.class).setPrimaryClip(
                ClipData.newPlainText("TelecomProbe", report() + "\n" + history(this)));
            Toast.makeText(this, "报告已复制", Toast.LENGTH_SHORT).show();
        });
        button(logs, "清空事件", () -> prefs(this).edit().clear().apply());

        label("事件 · 最新在前", 17);
        events = label("", 13);
        events.setTextIsSelectable(true);
    }

    public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        log(this, report());
        refresh();
    }

    public void onResume() {
        super.onResume();
        changed = () -> events.setText(history(this));
        refresh();
    }

    public void onPause() {
        changed = null;
        super.onPause();
    }

    public void onDestroy() {
        cancel();
        super.onDestroy();
    }

    void refresh() {
        status.setText(report());
        events.setText(history(this));
    }

    String report() {
        StringBuilder s = new StringBuilder();
        s.append("report=").append(REPORT_VERSION).append(" probe=").append(PROBE_VERSION).append('\n');
        s.append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(" · Android ").append(Build.VERSION.RELEASE)
            .append(" / API ").append(Build.VERSION.SDK_INT).append('\n');
        s.append("Telecom feature=")
            .append(getPackageManager().hasSystemFeature(PackageManager.FEATURE_TELECOM));
        try {
            String pkg = tm.getDefaultDialerPackage();
            s.append("\n电话应用 ").append(pkg);
            if (pkg != null) s.append(' ').append(getPackageManager().getPackageInfo(pkg, 0).versionName);
        } catch (Exception e) {
            s.append(' ').append(e.getClass().getSimpleName());
        }
        for (ProbeLines.Line line : ProbeLines.ALL) {
            int expected = ProbeLines.accountCapabilities(line);
            s.append('\n').append(line.id).append(" [").append(line.label).append("] ");
            try {
                PhoneAccountHandle h = handle(this, line.id);
                PhoneAccount p = tm.getPhoneAccount(h);
                if (p == null) {
                    s.append("未注册或不可见 expectedCaps=0x")
                        .append(Integer.toHexString(expected)).append(" [")
                        .append(ProbeLines.phoneCaps(expected)).append(']');
                    continue;
                }
                int caps = p.getCapabilities();
                s.append(p.isEnabled() ? "已启用" : "等待手动启用");
                s.append(" caps=0x").append(Integer.toHexString(caps))
                    .append(" [").append(ProbeLines.phoneCaps(caps)).append(']');
                s.append(" expectedCaps=0x").append(Integer.toHexString(expected))
                    .append(" [").append(ProbeLines.phoneCaps(expected)).append(']');
                s.append(" schemes=").append(p.getSupportedUriSchemes());
                if (p.isEnabled()) {
                    s.append(" 入=").append(permitted(h, true))
                        .append(" 出=").append(permitted(h, false));
                }
            } catch (SecurityException e) {
                s.append("查询受限 · 刷新可申请权限");
            } catch (RuntimeException e) {
                s.append(' ').append(e.getClass().getSimpleName());
            }
        }
        s.append('\n').append(Calls.summary());
        return s.toString();
    }

    String permitted(PhoneAccountHandle h, boolean incoming) {
        try {
            return String.valueOf(incoming ? tm.isIncomingCallPermitted(h) : tm.isOutgoingCallPermitted(h));
        } catch (SecurityException e) {
            return "受限";
        } catch (RuntimeException e) {
            return e.getClass().getSimpleName();
        }
    }

    void accounts(boolean add) {
        for (ProbeLines.Line line : ProbeLines.ALL) {
            try {
                PhoneAccountHandle h = handle(this, line.id);
                if (add) {
                    int caps = ProbeLines.accountCapabilities(line);
                    PhoneAccount account = PhoneAccount.builder(h, line.label)
                        .setCapabilities(caps)
                        .setShortDescription(line.video ? "语音+视频" : "仅语音")
                        .setSupportedUriSchemes(Arrays.asList("tel", "sip"))
                        .setHighlightColor(line.video ? 0xff00766f : 0xff7540aa)
                        .build();
                    tm.registerPhoneAccount(account);
                    log(this, line.id + " 注册请求完成 caps=0x" + Integer.toHexString(caps)
                        + " [" + ProbeLines.phoneCaps(caps) + "]");
                } else {
                    tm.unregisterPhoneAccount(h);
                    log(this, line.id + " 移除请求完成");
                }
            } catch (RuntimeException e) {
                log(this, line.id + " " + e);
            }
        }
        log(this, report());
    }

    void settings() {
        for (String action : new String[]{TelecomManager.ACTION_CHANGE_PHONE_ACCOUNTS,
            TelecomManager.ACTION_SHOW_CALL_SETTINGS, android.provider.Settings.ACTION_SETTINGS}) {
            try {
                startActivity(new Intent(action));
                log(this, action);
                return;
            } catch (RuntimeException e) {
                log(this, action + " " + e);
            }
        }
    }

    boolean ready(ProbeLines.Line line) {
        PhoneAccount p;
        try {
            p = tm.getPhoneAccount(handle(this, line.id));
        } catch (SecurityException e) {
            log(this, "账户查询受限，尝试实际请求");
            return true;
        }
        if (p != null && p.isEnabled()) return true;
        log(this, line.id + " 请先注册并在电话设置中启用");
        return false;
    }

    void incoming(String id, int videoState) {
        ProbeLines.Line line = ProbeLines.get(id);
        if (line == null) return;
        try {
            if (!ready(line)) return;
            boolean video = ProbeLines.isVideoState(videoState);
            Bundle b = new Bundle();
            b.putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, Calls.number(line.id));
            if (video) b.putInt(TelecomManager.EXTRA_INCOMING_VIDEO_STATE, videoState);
            log(this, line.id + (video ? " 请求视频来电 " : " 请求语音来电 ")
                + ProbeLines.videoStateFull(videoState) + " locked="
                + getSystemService(android.app.KeyguardManager.class).isKeyguardLocked());
            tm.addNewIncomingCall(handle(this, line.id), b);
        } catch (RuntimeException e) {
            log(this, line.id + " 来电 " + e);
        }
    }

    void delay(String id, int videoState) {
        ProbeLines.Line line = ProbeLines.get(id);
        if (line == null || !ready(line)) return;
        cancel();
        pending = () -> {
            pending = null;
            incoming(id, videoState);
        };
        ui.postDelayed(pending, 10_000);
        log(this, line.id + (ProbeLines.isVideoState(videoState) ? " 视频来电" : " 语音来电")
            + " 已定时，可立即锁屏");
    }

    void cancel() {
        if (pending != null) {
            ui.removeCallbacks(pending);
            pending = null;
            log(this, "定时取消");
        }
    }

    void stop() {
        cancel();
        Calls.endAll();
        log(this, "结束所有模拟通话");
    }

    void command(String cmd) {
        String result = Calls.command(cmd);
        log(this, "CMD " + cmd + " -> " + result);
    }

    void outgoing(String id, int videoState) {
        ProbeLines.Line line = ProbeLines.get(id);
        if (line == null) return;
        try {
            if (!ready(line)) return;
            if (checkSelfPermission(android.Manifest.permission.CALL_PHONE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.CALL_PHONE}, 1);
                log(this, "如同意电话权限，请再点一次呼出");
                return;
            }
            boolean video = ProbeLines.isVideoState(videoState);
            Bundle b = new Bundle();
            b.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle(this, line.id));
            if (video) b.putInt(TelecomManager.EXTRA_START_CALL_WITH_VIDEO_STATE, videoState);
            log(this, line.id + (video ? " 请求视频呼出 " : " 请求语音呼出 ")
                + ProbeLines.videoStateFull(videoState));
            tm.placeCall(Uri.parse("sip:test" + line.id + "@probe.invalid"), b);
        } catch (RuntimeException e) {
            log(this, line.id + " 呼出 " + e);
        }
    }
}
