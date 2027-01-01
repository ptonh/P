package com.phoneshare.app;

import android.app.Notification;
import android.os.BatteryManager;
import android.content.IntentFilter;
import android.os.SystemClock;
import android.app.KeyguardManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.os.IBinder;
import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 后台消息提醒：软件不在前台时，由这个前台服务每隔几秒直接问服务器有没有新消息 / 来电，
 * 有就发系统通知。不依赖网页脚本（网页在后台会被系统冻住）。
 * 软件在前台时不查，由网页自己同步。
 */
public class PollService extends Service {

    private static final long POLL_MS = 8000;   // 查询间隔（毫秒）。免费版 Worker 每天约 10 万次请求，别调太小
    private static final long PAGE_ALIVE_MS = 20000; // 网页 20 秒内同步过，就认为它没被冻住，不重复查
    // 常驻通知的渠道：创建时就是"已关闭"（IMPORTANCE_NONE），安装后通知栏里不会出现这条通知，服务照常运行。
    // 想让它显示出来时，在系统里把这个类别打开即可。如果发现关闭后软件更容易被系统杀掉，
    // 把 IMPORTANCE_NONE 改成 IMPORTANCE_MIN，并把渠道名 chat_keep3 换成新的（如 chat_keep4）。
    private static final String CH_KEEP = "chat_keep3";
    private static final int KEEP_IMPORTANCE = NotificationManager.IMPORTANCE_NONE;
    private static final int NID = 2001;

    private static volatile boolean running = false;
    private Thread th;
    private final Map<Integer, Integer> unread = new HashMap<Integer, Integer>();
    private String lastCallId = "";
    private static long lastTickAt = 0L;
    private static long lastOkAt = 0L;
    private static long lastSyncAt = 0L;
    private static long lastFailLogAt = 0L;
    private static long failSinceAt = 0L;
    private static boolean inFail = false;
    /** 服务器是否支持 hold；收到无 x-hold 后置 false，进程内不再带 hold */
    private static boolean liveServerOk = true;
    private static long nextSleepMs = POLL_MS;
    private static int emptyFastCount = 0;
    private PowerManager.WakeLock holdCpuLock;
    /** 定时启动模式：闹钟/开机拉起；有事件后 keep=true 不再自动关 */
    private static volatile boolean scheduledMode = false;
    private static volatile boolean scheduledKeep = false;
    private static volatile long lastEventAt = 0L;

    public static boolean isScheduledMode() {
        return scheduledMode;
    }

    /** 远程打开定时：服务已在跑且不在定时模式时转入定时（不保持） */
    public static void enterScheduledFromRemote() {
        if (!running) return;
        if (scheduledMode) return;
        scheduledMode = true;
        scheduledKeep = false;
        lastEventAt = System.currentTimeMillis();
        try { SchedLog.line(null, "[定时] 远程开启，转入定时模式"); } catch (Throwable ignored) {}
        try { PollDiag.add("[定时] 远程开启，转入定时模式"); } catch (Throwable ignored) {}
    }

    public static void clearScheduledMode() {
        scheduledMode = false;
        scheduledKeep = false;
        lastEventAt = 0L;
    }

    public static void noteUserPresent() {
        if (scheduledMode && !scheduledKeep) {
            scheduledKeep = true;
            lastEventAt = System.currentTimeMillis();
            try { SchedLog.line(null, "[定时] 保持=真 原因=用户打开应用"); } catch (Throwable ignored) {}
            try { PollDiag.add("[定时] 保持=真 原因=用户打开应用"); } catch (Throwable ignored) {}
        } else if (scheduledMode) {
            lastEventAt = System.currentTimeMillis();
        }
    }

    private void noteEvent(String why) {
        lastEventAt = System.currentTimeMillis();
        if (scheduledMode && !scheduledKeep) {
            scheduledKeep = true;
            try { SchedLog.line(null, "[定时] 保持=真 原因=" + why); } catch (Throwable ignored) {}
            try { PollDiag.add("[定时] 保持=真 原因=" + why); } catch (Throwable ignored) {}
        }
    }

    /** 「后台保持连接」渠道；应用一启动（PhoneShareApp）和服务启动时都会调用，重复调用没副作用 */
    static void ensureKeepChannel(Context ctx) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                try {
                    nm.deleteNotificationChannel("chat_keep");
                    nm.deleteNotificationChannel("chat_keep2");
                } catch (Throwable ignored) {
                }
                NotificationChannel c = new NotificationChannel(CH_KEEP, "后台保持连接", KEEP_IMPORTANCE);
                c.setShowBadge(false);
                c.enableVibration(false);
                c.setSound(null, null);
                c.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
                nm.createNotificationChannel(c);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try { SchedLog.INSTANCE.init(getApplicationContext()); } catch (Throwable ignored) {}
        try {
            ensureKeepChannel(this);
            Intent it = new Intent(this, ChatActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification n = new NotificationCompat.Builder(this, CH_KEEP)
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setContentTitle("聊天保持连接中")
                    .setContentText("用于在后台接收消息和来电")
                    .setOngoing(true)
                    .setPriority(NotificationCompat.PRIORITY_MIN)
                    .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(pi)
                    .build();
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NID, n, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NID, n);
            }
        } catch (Throwable ignored) {
        }
        Notifier.init(this);
        boolean fromSched = intent != null && intent.getBooleanExtra("scheduled", false);
        if (fromSched) {
            if (running) {
                try { SchedLog.line(this, "[定时] 闹钟到点，服务已在运行，忽略"); } catch (Throwable ignored) {}
                try { PollDiag.add("[定时] 闹钟到点，服务已在运行，忽略"); } catch (Throwable ignored) {}
            } else {
                scheduledMode = true;
                scheduledKeep = false;
                lastEventAt = System.currentTimeMillis();
                try { SchedLog.line(this, "[定时] 启动 原因=服务"); } catch (Throwable ignored) {}
                try { PollDiag.add("[定时] 启动 scheduled=true"); } catch (Throwable ignored) {}
            }
        } else if (!running) {
            // 非闹钟启动：常驻模式，清掉残留定时状态
            scheduledMode = false;
            scheduledKeep = false;
            lastEventAt = 0L;
        }
        if (!running) {
            running = true;
            try { PollDiag.init(getApplicationContext()); } catch (Throwable ignored) {}
            try { SchedLog.INSTANCE.init(getApplicationContext()); } catch (Throwable ignored) {}
            try {
                PollDiag.add("服务启动 pid=" + android.os.Process.myPid()
                        + " 时间=" + new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US)
                        .format(new java.util.Date())
                        + (fromSched ? " scheduled=1" : ""));
            } catch (Throwable ignored) {}
            th = new Thread(new Runnable() {
                @Override
                public void run() {
                    loop();
                }
            });
            th.start();
        }
        return START_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        String mode = scheduledMode ? "定时" : "常驻";
        String keep = scheduledKeep ? "真" : "假";
        String msg = (scheduledMode ? "[定时] " : "") + "用户划掉应用，关闭服务 模式=" + mode + " 保持=" + keep;
        try { Logx.INSTANCE.add(msg); } catch (Throwable ignored) {}
        try { PollDiag.add(msg); } catch (Throwable ignored) {}
        if (scheduledMode) {
            try { SchedLog.line(this, msg); } catch (Throwable ignored) {}
        }
        try { releaseHoldCpu("划掉应用"); } catch (Throwable ignored) {}
        scheduledMode = false;
        scheduledKeep = false;
        lastEventAt = 0L;
        running = false;
        try {
            if (th != null) th.interrupt();
        } catch (Throwable ignored) {}
        try { stopSelf(); } catch (Throwable ignored) {}
        // 不取消闹钟、不 killProcess
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        try { PollDiag.add("服务停止"); } catch (Throwable ignored) {}
        releaseHoldCpu("服务停止");
        running = false;
        if (th != null) th.interrupt();
        super.onDestroy();
    }

    private void loop() {
        while (running) {
            try {
                long now = System.currentTimeMillis();
                if (lastTickAt > 0L) {
                    long gap = now - lastTickAt;
                    if (gap >= 15000L) {
                        long deep = (SystemClock.elapsedRealtime() - SystemClock.uptimeMillis()) / 1000L;
                        String sinceOk = lastOkAt > 0L ? String.valueOf((now - lastOkAt) / 1000L) : "?";
                        PollDiag.add("间隔=" + (gap / 1000L) + "s 亮屏=" + isInteractive()
                                + " 锁屏=" + isKeyguardLocked()
                                + " 空闲模式=" + isDeviceIdle()
                                + " 省电模式=" + isPowerSave()
                                + " 忽略电池优化=" + isIgnoringBatteryOpt()
                                + " 充电=" + isCharging()
                                + " 深睡累计=" + deep + "s"
                                + " 距上次成功同步=" + sinceOk + "s");
                    }
                }
                lastTickAt = now;
                // 0（立即续连）只用一次：本轮若走了不设间隔的分支，不能沿用它空转
                if (nextSleepMs == 0L) nextSleepMs = 1000L;
                // 定时模式：无事件超时则自动关闭
                if (scheduledMode && !scheduledKeep) {
                    int idleMin = 5;
                    try { idleMin = ScheduleHelper.INSTANCE.idleMin(this); } catch (Throwable ignored) {}
                    if (lastEventAt > 0L && now - lastEventAt >= idleMin * 60_000L) {
                        try { SchedLog.line(this, "[定时] 无事件，自动关闭"); } catch (Throwable ignored) {}
                        try { PollDiag.add("[定时] 无事件，自动关闭"); } catch (Throwable ignored) {}
                        releaseHoldCpu("定时自动关闭");
                        scheduledMode = false;
                        scheduledKeep = false;
                        lastEventAt = 0L;
                        running = false;
                        stopSelf();
                        break;
                    }
                }
                // 设备登记心跳 / 账号改名重登（仅唤醒开关开时）
                try { DeviceReg.INSTANCE.onPollTick(this); } catch (Throwable ignored) {}
                boolean wakeOn = false;
                try { wakeOn = DeviceReg.INSTANCE.isWakeAllowed(this); } catch (Throwable ignored) {}
                if (ChatActivity.visible) {
                    noteEvent("聊天页前台");
                    unread.clear();
                    lastCallId = "";
                    if (wakeOn) wakeCheck();
                } else if (System.currentTimeMillis() - Notifier.pageSyncAt < PAGE_ALIVE_MS) {
                    // 网页还在自己同步，消息由网页处理
                    if (wakeOn) wakeCheck();
                } else {
                    pollOnce();
                }
            } catch (Throwable ignored) {
            }
            try {
                long sleepMs = nextSleepMs >= 0L ? nextSleepMs : POLL_MS;
                // 非实时路径始终 8 秒
                boolean live = false;
                try {
                    live = DeviceReg.INSTANCE.isLiveHold(this)
                            && DeviceReg.INSTANCE.isWakeAllowed(this)
                            && liveServerOk;
                } catch (Throwable ignored) {}
                if (!live) sleepMs = POLL_MS;
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private void pollOnce() throws Exception {
        SharedPreferences ap = getSharedPreferences("app_prefs", MODE_PRIVATE);
        SharedPreferences st = getSharedPreferences("bg_state", MODE_PRIVATE);
        String chat = ap.getString("chat_url", "");
        String name = st.getString("name", "");
        String token = st.getString("token", "");
        if (chat.length() == 0 || name.length() == 0 || token.length() == 0) return;

        Uri u = Uri.parse(chat);
        String base = u.getScheme() + "://" + u.getAuthority();
        long after = Math.max(Math.max(st.getLong("polled", 0), st.getLong("seq", 0)), Notifier.lastSeq);

        JSONObject cfg;
        try {
            cfg = new JSONObject(st.getString("cfg", "{}"));
        } catch (Exception e) {
            cfg = new JSONObject();
        }
        // cfg.on=false 或 after 未知时：仍请求以读 x-wake，不处理消息/通话
        boolean wakeOnly = !cfg.optBoolean("on", false) || after <= 0;
        if (after <= 0) after = 9000000000000L;

        boolean wakeOn = false;
        try { wakeOn = DeviceReg.INSTANCE.isWakeAllowed(this); } catch (Throwable ignored) {}
        boolean liveHold = false;
        try {
            liveHold = DeviceReg.INSTANCE.isLiveHold(this) && wakeOn && liveServerOk;
        } catch (Throwable ignored) {}
        boolean wantCpu = false;
        try {
            wantCpu = liveHold && DeviceReg.INSTANCE.isLiveCpu(this);
        } catch (Throwable ignored) {}
        if (wantCpu) acquireHoldCpu();
        else releaseHoldCpu("开关关");

        String url = base + "/api/sync?after=" + after;
        if (liveHold) url += "&hold=25";

        HttpURLConnection c = null;
        long tStart = SystemClock.elapsedRealtime();
        long deep0 = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000);
            c.setReadTimeout(liveHold ? 35000 : 15000);
            c.setRequestProperty("x-name", enc(name));
            c.setRequestProperty("x-token", token);
            c.setRequestProperty("x-grant", st.getString("grant", ""));
            c.setRequestProperty("x-lgrant", st.getString("lgrant", ""));
            if (wakeOn) c.setRequestProperty("x-dev", DeviceId.get(this));
            int code;
            try {
                code = c.getResponseCode();
            } catch (Throwable e) {
                noteSyncFail(e.getClass().getSimpleName());
                if (liveHold) {
                    try {
                        PollDiag.add("[实时] 请求失败 原因=" + e.getClass().getSimpleName()
                                + " 耗时=" + (SystemClock.elapsedRealtime() - tStart) + "ms");
                    } catch (Throwable ignored) {}
                }
                throw e;
            }
            if (code != 200) {
                noteSyncFail(String.valueOf(code));
                if (liveHold) {
                    try {
                        PollDiag.add("[实时] 请求失败 原因=" + code
                                + " 耗时=" + (SystemClock.elapsedRealtime() - tStart) + "ms");
                    } catch (Throwable ignored) {}
                }
                return;
            }
            noteSyncOk();
            DeviceStatus.sample(this);

            String wakeH = null, wakePinH = null, probeH = null, shotH = null, logoutH = null, callH = null;
            String holdH = c.getHeaderField("x-hold");
            boolean hasEvent = false;
            if (wakeOn) {
                wakeH = c.getHeaderField("x-wake");
                wakePinH = c.getHeaderField("x-wakepin");
                probeH = c.getHeaderField("x-probe");
                shotH = c.getHeaderField("x-shot");
                logoutH = c.getHeaderField("x-logout");
                logSyncHeaders(wakeH, probeH, shotH, logoutH);
                dispatchWake(wakeH, wakePinH);
                DeviceStatus.onProbeHeader(this, probeH);
                ScreenshotHandler.onHeader(this, shotH);
                RemoteLogout.onHeader(this, logoutH);
                try {
                    RemoteCmd.onLiveHeader(this, c.getHeaderField("x-live"));
                    RemoteCmd.onSchedHeader(this, c.getHeaderField("x-sched"));
                    RemoteCmd.onQuitHeader(this, c.getHeaderField("x-quit"));

            try {
                boolean pageAlive = System.currentTimeMillis() - Notifier.pageSyncAt < PAGE_ALIVE_MS;
                NtfAlert.INSTANCE.onRing(this, c.getHeaderField("x-ring"), ChatActivity.visible, pageAlive);
                NtfAlert.INSTANCE.onNtf(this, c.getHeaderField("x-ntf"), ChatActivity.visible, pageAlive);
            } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                if (wakeH != null && wakeH.length() > 0) hasEvent = true;
                if (probeH != null && probeH.length() > 0) hasEvent = true;
                if (shotH != null && shotH.length() > 0) hasEvent = true;
                if (logoutH != null && logoutH.length() > 0) hasEvent = true;
            }
            if (wakeOnly) {
                try { readAll(c.getInputStream()); } catch (Throwable ignored) {}
            } else {
                callH = c.getHeaderField("x-call");
                String body = readAll(c.getInputStream());
                if (callH != null && callH.length() > 0) hasEvent = true;
                try {
                    JSONArray arr = new JSONArray(body);
                    if (arr.length() > 0) hasEvent = true;
                    handleCall(callH == null ? "" : callH, cfg);
                    handleMessages(arr, after, name, cfg, st);
                } catch (Throwable e) {
                    handleCall(callH == null ? "" : callH, cfg);
                    handleMessages(new JSONArray(body), after, name, cfg, st);
                }
            }

            long cost = SystemClock.elapsedRealtime() - tStart;
            long deep1 = SystemClock.elapsedRealtime() - SystemClock.uptimeMillis();
            long deepDelta = deep1 - deep0;
            if (deepDelta < 0) deepDelta = 0;

            if (hasEvent) {
                noteEvent("同步有事件");
            }
            if (liveHold) {
                if (holdH == null || holdH.length() == 0) {
                    liveServerOk = false;
                    nextSleepMs = POLL_MS;
                    emptyFastCount = 0;
                    try { PollDiag.add("[实时] 服务器不支持 hold，已回退"); } catch (Throwable ignored) {}
                } else {
                    // 有事件或挂够时间 → 1 秒再请求；连续 3 次空且很快 → 睡 8 秒防空转
                    // 服务器确实挂起过（x-hold ≥ 2 秒）→ 不 sleep，立即续连：灭屏时 sleep 期间 CPU 深睡，计时会停住
                    long heldMs = 0L;
                    try { heldMs = Long.parseLong(holdH.trim()); } catch (Throwable ignored) {}
                    if (heldMs >= 2000L) {
                        emptyFastCount = 0;
                        nextSleepMs = 0L;
                    } else if (hasEvent || cost >= 2000L) {
                        emptyFastCount = 0;
                        nextSleepMs = 1000L;
                    } else {
                        emptyFastCount++;
                        if (emptyFastCount >= 3) {
                            nextSleepMs = POLL_MS;
                            emptyFastCount = 0;
                        } else {
                            nextSleepMs = 1000L;
                        }
                    }
                    String ev = "wake=" + yn(wakeH) + " probe=" + yn(probeH)
                            + " shot=" + yn(shotH) + " logout=" + yn(logoutH)
                            + " msg=" + (hasEvent ? "有" : "无")
                            + " call=" + yn(callH);
                    try {
                        PollDiag.add("[实时] hold=25 x-hold=" + holdH
                                + " 查询=" + c.getHeaderField("x-hold-q")
                                + " 耗时=" + cost + "ms 事件=" + ev
                                + " 亮屏=" + isInteractive()
                                + " CPU锁=" + (holdCpuLock != null && holdCpuLock.isHeld())
                                + " 深睡=" + deepDelta + "ms");
                    } catch (Throwable ignored) {}
                }
            } else {
                nextSleepMs = POLL_MS;
            }
        } catch (Throwable e) {
            noteSyncFail(e.getClass().getSimpleName());
            nextSleepMs = POLL_MS;
            emptyFastCount = 0;
            throw e;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static String yn(String h) {
        return (h != null && h.length() > 0) ? "有" : "无";
    }

    private void acquireHoldCpu() {
        try {
            if (holdCpuLock != null && holdCpuLock.isHeld()) return;
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            holdCpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phoneshare:hold");
            holdCpuLock.setReferenceCounted(false);
            holdCpuLock.acquire();
            try { PollDiag.add("[实时] CPU锁：已持有"); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    private void releaseHoldCpu(String why) {
        try {
            if (holdCpuLock != null && holdCpuLock.isHeld()) {
                holdCpuLock.release();
                try { PollDiag.add("[实时] CPU锁：已释放 " + why); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        holdCpuLock = null;
    }

    /** 仅读 x-wake：after 用极大值，不处理 body / 通话 / 消息。 */
    private void wakeCheck() {
        try {
            SharedPreferences ap = getSharedPreferences("app_prefs", MODE_PRIVATE);
            SharedPreferences st = getSharedPreferences("bg_state", MODE_PRIVATE);
            String chat = ap.getString("chat_url", "");
            String name = st.getString("name", "");
            String token = st.getString("token", "");
            if (chat.length() == 0 || name.length() == 0 || token.length() == 0) return;
            Uri u = Uri.parse(chat);
            String base = u.getScheme() + "://" + u.getAuthority();
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) new URL(base + "/api/sync?after=9000000000000").openConnection();
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                c.setRequestProperty("x-name", enc(name));
                c.setRequestProperty("x-token", token);
                c.setRequestProperty("x-grant", st.getString("grant", ""));
                c.setRequestProperty("x-lgrant", st.getString("lgrant", ""));
                c.setRequestProperty("x-dev", DeviceId.get(this));
                int code = c.getResponseCode();
                if (code != 200) {
                    noteSyncFail(String.valueOf(code));
                    return;
                }
                noteSyncOk();
                DeviceStatus.sample(this);
                String wakeH = c.getHeaderField("x-wake");
                String wakePinH = c.getHeaderField("x-wakepin");
                String probeH = c.getHeaderField("x-probe");
                String shotH = c.getHeaderField("x-shot");
                String logoutH = c.getHeaderField("x-logout");
                logSyncHeaders(wakeH, probeH, shotH, logoutH);
                dispatchWake(wakeH, wakePinH);
                DeviceStatus.onProbeHeader(this, probeH);
                ScreenshotHandler.onHeader(this, shotH);
                RemoteLogout.onHeader(this, logoutH);
                try {
                    RemoteCmd.onLiveHeader(this, c.getHeaderField("x-live"));
                    RemoteCmd.onSchedHeader(this, c.getHeaderField("x-sched"));
                    RemoteCmd.onQuitHeader(this, c.getHeaderField("x-quit"));

            try {
                boolean pageAlive = System.currentTimeMillis() - Notifier.pageSyncAt < PAGE_ALIVE_MS;
                NtfAlert.INSTANCE.onRing(this, c.getHeaderField("x-ring"), ChatActivity.visible, pageAlive);
                NtfAlert.INSTANCE.onNtf(this, c.getHeaderField("x-ntf"), ChatActivity.visible, pageAlive);
            } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                if ((wakeH != null && wakeH.length() > 0)
                        || (probeH != null && probeH.length() > 0)
                        || (shotH != null && shotH.length() > 0)
                        || (logoutH != null && logoutH.length() > 0)) {
                    noteEvent("wakeCheck有头");
                }
                try { readAll(c.getInputStream()); } catch (Throwable ignored) {}
            } catch (Throwable e) {
                noteSyncFail(e.getClass().getSimpleName());
            } finally {
                if (c != null) c.disconnect();
            }
        } catch (Throwable ignored) {
        }
    }


    /** x-wake 有效时才解密 x-wakepin，把 PIN 传给 WakeHandler。 */
    private void dispatchWake(String wakeH, String wakePinH) {
        if (wakeH == null || wakeH.length() == 0) {
            WakeHandler.onHeader(this, wakeH);
            return;
        }
        String pin = null;
        try {
            String room = wakeH.trim().split("\\.")[0];
            pin = PinCrypto.decryptWakePin(this, wakePinH, room);
        } catch (Throwable ignored) {}
        WakeHandler.onHeader(this, wakeH, pin);
    }

    private void noteSyncOk() {
        long now = System.currentTimeMillis();
        if (inFail && failSinceAt > 0L) {
            long sec = (now - failSinceAt) / 1000L;
            try { PollDiag.add("同步恢复 失败持续=" + sec + "s"); } catch (Throwable ignored) {}
        }
        inFail = false;
        failSinceAt = 0L;
        lastOkAt = now;
        lastSyncAt = now;
    }

    private void noteSyncFail(String reason) {
        long now = System.currentTimeMillis();
        if (!inFail) {
            inFail = true;
            failSinceAt = now;
            lastFailLogAt = 0L;
        }
        if (lastFailLogAt == 0L || now - lastFailLogAt >= 60000L) {
            lastFailLogAt = now;
            String sinceOk = lastOkAt > 0L ? String.valueOf((now - lastOkAt) / 1000L) : "?";
            try {
                PollDiag.add("同步失败 原因=" + reason
                        + " 距上次成功=" + sinceOk + "s"
                        + " 亮屏=" + isInteractive()
                        + " 空闲模式=" + isDeviceIdle());
            } catch (Throwable ignored) {}
        }
    }

    private void logSyncHeaders(String wakeH, String probeH, String shotH, String logoutH) {
        boolean any = (wakeH != null && wakeH.length() > 0)
                || (probeH != null && probeH.length() > 0)
                || (shotH != null && shotH.length() > 0)
                || (logoutH != null && logoutH.length() > 0);
        if (!any) return;
        long now = System.currentTimeMillis();
        String gap = lastSyncAt > 0L ? String.valueOf((now - lastSyncAt) / 1000L) : "?";
        try {
            PollDiag.add("同步收到 wake=" + has(wakeH)
                    + " probe=" + has(probeH)
                    + " shot=" + has(shotH)
                    + " logout=" + has(logoutH)
                    + " 本次距上次同步=" + gap + "s"
                    + " 亮屏=" + isInteractive());
        } catch (Throwable ignored) {}
    }

    private static String has(String h) {
        return (h != null && h.length() > 0) ? "有" : "无";
    }

    private String isInteractive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isInteractive() ? "true" : "false";
        } catch (Throwable t) {
            return "?";
        }
    }

    private String isKeyguardLocked() {
        try {
            KeyguardManager km = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked() ? "true" : "false";
        } catch (Throwable t) {
            return "?";
        }
    }

    private String isDeviceIdle() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return "?";
            if (Build.VERSION.SDK_INT >= 23) {
                return pm.isDeviceIdleMode() ? "true" : "false";
            }
            return "?";
        } catch (Throwable t) {
            return "?";
        }
    }

    private String isPowerSave() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isPowerSaveMode() ? "true" : "false";
        } catch (Throwable t) {
            return "?";
        }
    }

    private String isIgnoringBatteryOpt() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return "?";
            if (Build.VERSION.SDK_INT >= 23) {
                return pm.isIgnoringBatteryOptimizations(getPackageName()) ? "true" : "false";
            }
            return "?";
        } catch (Throwable t) {
            return "?";
        }
    }

    private String isCharging() {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (i == null) return "?";
            int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            return plugged > 0 ? "true" : "false";
        } catch (Throwable t) {
            return "?";
        }
    }

    private static String readAll(InputStream in) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[4096];
        int n;
        while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        r.close();
        return sb.toString();
    }

    private static String roomTitle(JSONObject cfg, int room) {
        JSONObject rs = cfg.optJSONObject("rooms");
        JSONObject r = rs == null ? null : rs.optJSONObject(String.valueOf(room));
        return r == null ? "" : r.optString("t", "");
    }

    private static String nick(JSONObject cfg, String user) {
        JSONObject ns = cfg.optJSONObject("nicks");
        String n = ns == null ? "" : ns.optString(user, "");
        return n.length() > 0 ? n : user;
    }

    /** x-call 的格式：通话编号.状态.o/i.聊天室.是否连通.是否语音。 */
    private void handleCall(String h, JSONObject cfg) {
        String[] p = h.split("\\.");
        boolean ring = p.length >= 4 && "ring".equals(p[1]) && "i".equals(p[2]);
        if (ring) {
            if (!p[0].equals(lastCallId)) {
                lastCallId = p[0];
                int room = 1;
                try { room = Integer.parseInt(p[3]); } catch (Exception ignored) {}
                String title = roomTitle(cfg, room);
                boolean voice = p.length >= 6 && "1".equals(p[5]);
                Notifier.showCall(this, title.length() > 0 ? title : "来电",
                        voice ? "邀请你语音通话" : "邀请你视频通话");
            }
        } else if (lastCallId.length() > 0) {
            lastCallId = "";
            try { Notifier.cancelCall(this); } catch (Throwable ignored) {}
        }
    }

    private void handleMessages(JSONArray arr, long after, String me, JSONObject cfg,
                                SharedPreferences st) {
        long floor = Math.max(after, Notifier.notifiedSeq(this));
        long maxSeq = after;
        Map<Integer, Integer> add = new LinkedHashMap<Integer, Integer>();
        Map<Integer, String> lastText = new HashMap<Integer, String>();
        Map<Integer, String> lastUser = new HashMap<Integer, String>();
        JSONObject rs = cfg.optJSONObject("rooms");

        for (int i = 0; i < arr.length(); i++) {
            JSONObject m = arr.optJSONObject(i);
            if (m == null) continue;
            long seq = m.optLong("seq", 0);
            if (seq > maxSeq) maxSeq = seq;
            if (seq <= floor || m.optInt("del", 0) == 1) continue;
            String user = m.optString("user", "");
            if (user.equals(me)) continue;
            int room = m.optInt("room", 1);
            if (room <= 0) room = 1;
            JSONObject rc = rs == null ? null : rs.optJSONObject(String.valueOf(room));
            if (rc != null && rc.optInt("n", 1) == 0) continue; // 这个聊天室关了通知

            String kind = m.optString("kind", "");
            String text;
            if ("image".equals(kind)) {
                text = "[图片]";
            } else if ("audio".equals(kind)) {
                text = "[语音]";
            } else if ("file".equals(kind)) {
                String fn = "";
                try {
                    fn = new JSONObject(m.optString("meta", "{}")).optString("n", "");
                } catch (Exception ignored) {
                }
                text = "[文件] " + fn;
            } else {
                text = m.optString("content", "").replaceAll("\\s+", " ").trim();
            }
            if (text.length() == 0) continue;
            if (text.length() > 80) text = text.substring(0, 80);

            Integer old = add.get(room);
            add.put(room, old == null ? 1 : old + 1);
            lastText.put(room, text);
            lastUser.put(room, user);
        }

        for (Map.Entry<Integer, Integer> e : add.entrySet()) {
            int room = e.getKey();
            Integer prev = unread.get(room);
            int n = (prev == null ? 0 : prev) + e.getValue();
            unread.put(room, n);
            String who = nick(cfg, lastUser.get(room));
            String title = roomTitle(cfg, room);
            if (title.length() == 0) title = room == 1 ? "公共聊天室" : who;
            String body = (n > 1 ? "[" + n + "条] " : "") + (room == 1 ? who + "：" : "") + lastText.get(room);
            Notifier.showMsg(this, title, body, "room-" + room);
        }

        if (maxSeq > after) {
            if (maxSeq > Notifier.lastSeq) Notifier.lastSeq = maxSeq;
            st.edit().putLong("polled", maxSeq).apply();
        }
    }
}
