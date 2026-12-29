package com.phoneshare.app;

import android.Manifest;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.KeyguardManager;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.provider.MediaStore;
import android.provider.Settings;
import android.content.ClipboardManager;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.MotionEvent;
import android.widget.ScrollView;
import java.text.SimpleDateFormat;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.Date;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.MediaScannerConnection;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.Environment;
import android.os.Message;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import android.text.InputType;
import android.util.Base64;
import android.util.Rational;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.graphics.Color;
import android.view.WindowManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowCompat;
import android.webkit.PermissionRequest;
import android.webkit.URLUtil;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import java.util.Map;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.os.Looper;
import android.os.Handler;
import android.view.animation.Animation;
import android.view.animation.AlphaAnimation;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 聊天网页的外壳。
 * - 聊天网址可在软件里设置（首次打开弹窗；之后长按桌面图标选"设置地址"，或页面打不开时点"修改地址"）。
 * - 视频嵌在聊天页里（iframe），所以软件负责：权限、选文件、下载、全屏、外链、系统通知、来电铃声、画中画。
 */
public class ChatActivity extends Activity {

    private static final String ACTION_SETTINGS = "com.phoneshare.app.SETTINGS";

    // 内置的聊天网址：没在软件里设置过时就用它，首次打开不再强制弹窗要求输入。
    // 换成你自己的聊天网址（带 https://）；设为 "" 则恢复"首次必须输入"。
    private static final String DEFAULT_CHAT_URL = "https://p.gth.dpdns.org/";

    private static final int REQ_MEDIA = 1;
    private static final int REQ_STORAGE = 2;
    private static final int REQ_NOTIF = 4;
    private static final int REQ_FILE = 3;
    private static final int REQ_CALL_PERM = 5;

    // 下载时网页把文件转成 base64 文本传给软件，限制大小防止内存溢出（约 50MB 文件）
    private static final int MAX_DATA_CHARS = 70 * 1024 * 1024;


    // 记录 <a download="文件名"> 的文件名，下载时用
    private static final String HOOK_JS =
            "(function(){if(window.__hk)return;window.__hk=1;"
            + "document.addEventListener('click',function(e){var a=e.target;"
            + "while(a&&a.tagName!=='A')a=a.parentNode;"
            + "if(a&&a.hasAttribute('download'))window.__dlName=a.getAttribute('download')||'';},true);})();";

    // 把网页的 Notification / showNotification 转给软件；监听视频页的 connected / ended / pip-fail
    private static final String NOTIFY_JS =
              "(function(){if(window.__nt)return;window.__nt=1;\n"
            + "function send(t,o){o=o||{};try{HostBridge.notify(String(t||''),String(o.body||''),String(o.tag||''));}catch(e){}}\n"
            + "function N(t,o){send(t,o);this.close=function(){};this.onclick=null;}\n"
            + "N.permission='granted';\n"
            + "N.requestPermission=function(cb){if(cb)cb('granted');return Promise.resolve('granted');};\n"
            + "try{Object.defineProperty(window,'Notification',{value:N,configurable:true,writable:true});}catch(e){window.Notification=N;}\n"
            + "try{if(window.ServiceWorkerRegistration){ServiceWorkerRegistration.prototype.showNotification=function(t,o){send(t,o);return Promise.resolve();};}}catch(e){}\n"
            + "var recent={};\n"
            + "try{var onm=window.newMsgNotice;if(typeof onm==='function'&&!onm.__f){var nw=function(list){var rv=onm.apply(this,arguments);try{var m=list[list.length-1],r=rmOf(m);if(sysOk()&&rsNtf(r)){var un=0;try{un=rsum[r].un||0;}catch(z){}var n=un>0?un:list.length;var tg='room-'+r;recent[tg]=Date.now();var ms=0;for(var i=0;i<list.length;i++){if(list[i].seq>ms)ms=list[i].seq;}HostBridge.notifyMsg(String(roomTitle(r)),String((n>1?'['+n+'条] ':'')+(r===1?dispName(m.user)+'：':'')+msgTxt(m).slice(0,80)),tg,String(ms));}}catch(x){}return rv;};nw.__f=1;window.newMsgNotice=nw;}}catch(e){}\n"
            + "try{var oss=window.sysShow;if(typeof oss==='function'&&!oss.__s){var ns=function(t,b,tg){try{if(tg&&String(tg).indexOf('room-')===0&&recent[tg]&&Date.now()-recent[tg]<3000){return Promise.resolve();}}catch(x){}return oss.apply(this,arguments);};ns.__s=1;window.sysShow=ns;}}catch(e){}\n"
            + "window.__pipPrep=function(){try{var L=document.getElementById('vcL');if(!L)return;L.classList.remove('pip');if(L.classList.contains('mini')){if(window.vcMini)vcMini(false);else L.classList.remove('mini','bubble');}}catch(e){}};\n"
            + "window.addEventListener('message',function(e){var d=e.data;if(!d||d.source!=='vcall')return;var F=document.getElementById('vcF');if(!F||e.source!==F.contentWindow)return;if(d.type==='pip-fail'){e.stopImmediatePropagation();try{HostBridge.pip();}catch(x){}}},true);\n"
            + "var last=null;setInterval(function(){var on=false;try{on=!!(document.getElementById('vcF')&&vc&&vc.id&&vc.st==='act');}catch(x){}if(on!==last){last=on;try{HostBridge.call(on);}catch(x){}}},1000);\n"
            + "try{var oa=window.api;if(typeof oa==='function'&&!oa.__a){var na=function(p){try{var q=String(p);if(q.indexOf('/api/sync')===0){var mm=/after=(\\d+)/.exec(q);if(mm)HostBridge.seq(mm[1]);}}catch(x){}return oa.apply(this,arguments);};na.__a=1;window.api=na;}}catch(e){}\n"
            + "var lsA='',lsC='';setInterval(function(){try{var a=String(name)+'|'+String(token)+'|'+String(grant)+'|'+String(lgrant);if(a!==lsA){lsA=a;HostBridge.auth(String(name||''),String(token||''),String(grant||''),String(lgrant||''));}var c={on:!!sysOk(),rooms:{},nicks:{}};try{for(var i=0;i<rooms.length;i++){var rr=rooms[i];c.rooms[rr.id]={t:roomTitle(rr.id),n:rsNtf(rr.id)?1:0};}}catch(e1){}try{for(var u in prof){if(prof[u]&&prof[u].nick)c.nicks[u]=prof[u].nick;}}catch(e2){}var cs=JSON.stringify(c);if(cs!==lsC){lsC=cs;HostBridge.cfg(cs);}}catch(e){}},2000);\n"
            + "try{var ovf=window.vcFrame;if(typeof ovf==='function'&&!ovf.__v){var nvf=function(url){try{if(url){var u=new URL(url,location.href);if(window.__vurl){try{var o=new URL(window.__vurl);u.protocol=o.protocol;u.host=o.host;var au=o.searchParams.get('auth');if(au)u.searchParams.set('auth',au);}catch(x1){}}url=u.toString();var org=u.origin;try{if(vcFreeOn)vcFreeO=org;else if(vc&&vc.id)vc.origin=org;}catch(x2){}try{HostBridge.video(url);}catch(x3){}}}catch(x){}return ovf.call(this,url);};nvf.__v=1;window.vcFrame=nvf;}}catch(e){}\n"
            + "try{var ovi=window.vcShowIn;if(typeof ovi==='function'&&!ovi.__c){var nvi=function(id,room,voice){var fresh=(vcIn!==id);var rv=ovi.apply(this,arguments);try{if(fresh&&vcIn===id&&!document.hidden&&sysOk()){HostBridge.notify(String(roomTitle(room)),voice?'邀请你语音通话':'邀请你视频通话','vcall');}}catch(x){}return rv;};nvi.__c=1;window.vcShowIn=nvi;}}catch(e){}\n"
            + "try{var ovh=window.vcHideIn;if(typeof ovh==='function'&&!ovh.__c){var nvh=function(){var rv=ovh.apply(this,arguments);try{HostBridge.callEnd();}catch(x){}return rv;};nvh.__c=1;window.vcHideIn=nvh;}}catch(e){}\n"
            + "})();\n";

    // 只读探针：检测 WebView 对 showSaveFilePicker / OPFS 的真实支持（写 1KB 临时文件后删除）
    private static final String PROBE_JS =
              "(function(){if(window.__pr)return;window.__pr=1;"
            + "function P(s){try{console.log('[probe] '+s)}catch(e){}}"
            + "function T(name,fn){return new Promise(function(res){var done=0;"
            + "var t=setTimeout(function(){if(!done){done=1;P(name+' TIMEOUT 3s');res()}},3000);"
            + "Promise.resolve().then(fn).then("
            + "function(v){if(!done){done=1;clearTimeout(t);P(name+' OK '+(v===undefined?'':v));res()}},"
            + "function(e){if(!done){done=1;clearTimeout(t);P(name+' ERR '+(e&&e.name)+': '+(e&&e.message));res()}})})}"
            + "P('showSaveFilePicker='+typeof window.showSaveFilePicker+' showDirectoryPicker='+typeof window.showDirectoryPicker"
            + "+' getDirectory='+(navigator.storage?typeof navigator.storage.getDirectory:'nostorage')"
            + "+' FSFH='+typeof window.FileSystemFileHandle"
            + "+' createWritable='+(window.FileSystemFileHandle?typeof FileSystemFileHandle.prototype.createWritable:'n/a')"
            + "+' secure='+window.isSecureContext+' origin='+location.origin);"
            + "T('opfs-getDirectory',function(){return navigator.storage.getDirectory().then(function(d){window.__prd=d;return 'ok'})})"
            + ".then(function(){return T('opfs-getFileHandle',function(){return window.__prd.getFileHandle('probe-tmp',{create:true}).then(function(h){window.__prh=h;return 'ok'})})})"
            + ".then(function(){return T('opfs-createWritable',function(){return window.__prh.createWritable().then(function(w){window.__prw=w;return 'ok'})})})"
            + ".then(function(){return T('opfs-write',function(){return window.__prw.write(new Uint8Array(1024))})})"
            + ".then(function(){return T('opfs-close',function(){return window.__prw.close()})})"
            + ".then(function(){return T('opfs-getFile',function(){return window.__prh.getFile().then(function(f){return 'size='+f.size})})})"
            + ".then(function(){return T('opfs-keys',function(){var n=0;return (async function(){for await(var k of window.__prd.keys())n++;return 'n='+n})()})})"
            + ".then(function(){return T('opfs-remove',function(){return window.__prd.removeEntry('probe-tmp')})});"
            + "})();";

    // 临时补丁：WebView 暴露了无界面的 showSaveFilePicker，导致 lanSink 卡住；隐藏后走 OPFS
    private static final String SHIM_JS =
              "(function(){try{"
            + "['showSaveFilePicker','showDirectoryPicker'].forEach(function(k){"
            + "try{Object.defineProperty(window,k,{value:undefined,configurable:true,writable:true})}"
            + "catch(e){try{window[k]=undefined}catch(e2){}}});"
            + "console.log('[probe] shim picker='+typeof window.showSaveFilePicker+'/'+typeof window.showDirectoryPicker);"
            + "}catch(e){}})();";



    private FrameLayout root;
    private WebView webView;

    /** 供原生 cam 预览叠层使用 */
    public FrameLayout overlayRoot() { return root; }
    public WebView chatWebView() { return webView; }
    public boolean isSplashVisible() { return splashShown && !splashRemoved; }
    private ImageView splashView;
    private boolean splashShown = false;
    private boolean splashRemoved = false;
    private final Handler splashHandler = new Handler(Looper.getMainLooper());
    private volatile boolean edgeOn = false;
    private volatile int topInset = 0;
    private int kbPad = 0;
    private static final int KB_HOLD_MS = 0;
    private static final boolean KB_FOLLOW = false;
    private boolean kbAnimating = false;
    private boolean followBroken = false;
    private int animTarget = 0;
    private int animFrameCount = 0;
    private long animStartAt = 0L;
    private final java.util.HashSet<Integer> animImeValues = new java.util.HashSet<Integer>();
    private final java.util.ArrayList<long[]> kbSamples = new java.util.ArrayList<long[]>(); // [t, pad]
    private int kbLagMs = 0;
    private boolean animCapLogged = false;
    private long animEndAt = 0L;
    private boolean kbLagTailing = false;
    private final Runnable kbAnimWatchdog = new Runnable() {
        @Override public void run() {
            try {
                if (kbAnimating || kbLagTailing) {
                    finishKbFollow("保险");
                }
            } catch (Throwable ignored) {}
        }
    };
    private final Runnable kbLagTail = new Runnable() {
        @Override public void run() {
            try {
                if (!kbLagTailing || root == null) return;
                long now = android.os.SystemClock.uptimeMillis();
                int follow = sampleLatest();
                int lagged = sampleAt(now - kbLagMs);
                int pad = Math.max(follow, lagged);
                if (pad != kbPad) {
                    kbPad = pad;
                    updateWebViewTopMargin();
                }
                if (animEndAt > 0L && now - animEndAt >= kbLagMs) {
                    finishKbFollow("延迟收尾");
                } else {
                    try { root.postOnAnimation(this); } catch (Throwable e) {
                        try { root.postDelayed(this, 16); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {}
        }
    };
    private int lastIme = -1;
    /** 上次写入的输入法判断摘要，仅变化时再记 */
    private String lastImeJudgeKey = null;
    /** 主线程页面回调写入的当前页 host，桥线程只读，不调 WebView */
    private volatile String curHost = "";
    private boolean imeWorks = false;
    private int settledKb = 0;
    /** 当前焦点输入框是否密码型（由 AppWebView.onCreateInputConnection 更新） */
    private volatile boolean imePassword = false;
    private int heldKb = 0;
    private long heldSince = 0L;
    private long hideAt = 0L;
    private int lastKbScreenH = 0;
    private final Runnable kbRecheck = new Runnable() {
        @Override public void run() {
            try {
                // 保持结束：定时到点
                if (kbHoldLogActive) {
                    long now = android.os.SystemClock.uptimeMillis();
                    long held = hideAt > 0L ? (now - hideAt) : 0L;
                    try {
                        Logx.INSTANCE.add("[键盘保持] 结束 t=" + now + " 保持了=" + held + "毫秒 原因=定时");
                    } catch (Throwable ignored2) {}
                    kbHoldLogActive = false;
                }
                applyKeyboardInset(lastIme);
            } catch (Throwable ignored) {}
        }
    };
    private boolean kbPreWaiting = false;
    private int kbPrePad = 0;
    private long kbPreId = 0L;
    private long kbPreAt = 0L;
    private final Runnable kbPreTimeout = new Runnable() {
        @Override public void run() {
            finishKbPre("超时");
        }
    };
    // 仅诊断用，不改行为
    private int lastRawImeKb = -1;
    private int lastRawVisKb = -1;
    private int lastRawGap = -1;
    private boolean kbHoldLogActive = false;
    private final android.os.Handler touchDiagHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile boolean lightIcons = false;
    private AppChrome chrome;
    private SharedPreferences prefs;
    private ShareBridge shareBridge;
    private NativeLan nativeLan;
    private NativeRelay nativeRelay;
    private LocalMedia localMedia;
    private AlertDialog settingsDialog;
    private android.widget.Button btnControlPerm;
    private android.widget.Button btnOverlayPerm;
    private String pendingPerm;



    private String chatUrl = "";
    private String chatHost = "";
    // 视频页网址：软件里填了就用它；没填就用聊天脚本里设置的默认网址
    private String videoUrl = "";
    // 摄像头 / 麦克风放行的视频页域名：由聊天页真正打开的视频网址自动得出，不用手动填
    private volatile String videoHost = "";
    /** 主框架实际打开过的域名（仅当与聊天/视频配置同站时加入） */
    private final java.util.Set<String> runtimeHosts = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());

    
    private volatile boolean appBackOn = false;
    private volatile boolean inCall = false;
    private volatile boolean resumed = false;
    /** 软件是否在前台可见（后台查询服务据此决定要不要查） */
    static volatile boolean visible = false;
    private int pendingNtfRoom = 0;
    private boolean pageLoaded = false;
    /** 远程退出登录时取当前实例通知网页 */
    static WeakReference<ChatActivity> current;

    // 等待用户授权的摄像头/麦克风请求
    private PermissionRequest pendingMedia;
    private List<String> pendingMediaRes;

    // 等待用户授权存储权限的下载
    private String pendingName;
    private byte[] pendingBytes;

    private ValueCallback<Uri[]> fileCb;

    private View customView;
    private WebChromeClient.CustomViewCallback customCb;

    // ---------------------------------------------------------------- 生命周期

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            String vn = "?";
            int vc = 0;
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                vn = pi.versionName != null ? pi.versionName : "?";
                vc = pi.versionCode;
            } catch (Throwable ignored) {}
            Logx.INSTANCE.add("[版本] name=" + vn + " code=" + vc);
        } catch (Throwable ignored) {}

        prefs = getSharedPreferences("app_prefs", MODE_PRIVATE);
        chatUrl = prefs.getString("chat_url", "");
        if (chatUrl.length() == 0) chatUrl = normalizeUrl(DEFAULT_CHAT_URL);
        videoUrl = prefs.getString("video_url", "");
        chatHost = hostOf(chatUrl);
        if (prefs.getString("chat_url", "").length() == 0) {
            prefs.edit().putString("chat_url", chatUrl).apply(); // 让后台服务也能读到内置网址
        }
        if (videoUrl.length() > 0) videoHost = hostOf(videoUrl);
        if (chatHost.length() > 0) runtimeHosts.add(chatHost);
        if (videoHost.length() > 0) runtimeHosts.add(videoHost);
        localMedia = new LocalMedia(this);

        Notifier.init(this);
        new Thread(new Runnable() { public void run() { try { LanFetcher.cleanupStale(ChatActivity.this); } catch (Throwable ignored) {} } }).start(); // 安卓 13 会在这时弹出"允许通知"
        boolean askedNotif = false;
        if (Build.VERSION.SDK_INT >= 33) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
                askedNotif = true;
            }
        }
        // 本页是启动页：未同时弹通知权限时，在这里问一次通话权限
        if (!askedNotif) {
            askCallPermOnce();
        }
        applyBg();
        applyCallFlags(getIntent());
        processNtfRoomIntent(getIntent());
        capturePermIntent(getIntent());

        root = new FrameLayout(this);
        webView = new AppWebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        try {
            edgeOn = prefs.getBoolean("edge_last", false);
            lightIcons = prefs.getBoolean("light_last", false);
            Logx.INSTANCE.add("[沉浸] 启动恢复 edge=" + edgeOn + " light=" + lightIcons);
            if (edgeOn) {
                try { applyEdge(); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        maybeShowSplash();
        try {
            if (savedInstanceState == null) {
                SplashLink.INSTANCE.checkOnColdStart(this);
            }
        } catch (Throwable ignored) {}

        try {
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                    int top = 0;
                    int imeBottom = -1;
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            android.graphics.Insets si = insets.getInsets(
                                    WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                            top = si.top;
                            try {
                                imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom;
                                lastIme = imeBottom;
                                if (imeBottom > 0) imeWorks = true;
                            } catch (Throwable ignored2) {
                                imeBottom = -1;
                            }
                        } else {
                            top = insets.getSystemWindowInsetTop();
                        }
                    } catch (Throwable ignored) {}
                    if (top != topInset) {
                        topInset = top;
                        updateWebViewTopMargin();
                        pushSatCss();
                        logEdge();
                    }
                    // 键盘：先读 ime 再决定是否向下传递（避免 WebView 再缩一次）
                    applyKeyboardInset(imeBottom);
                    if (Build.VERSION.SDK_INT >= 30 && imeWorks) {
                        try {
                            return new WindowInsets.Builder(insets)
                                    .setInsets(WindowInsets.Type.ime(), android.graphics.Insets.NONE)
                                    .build();
                        } catch (Throwable ignored) {
                            return insets;
                        }
                    }
                    return insets;
                }
            });
            if (Build.VERSION.SDK_INT >= 20) {
                root.requestApplyInsets();
            }
            // 键盘动画：跟随底边距（API30+ 且 imeWorks 且 KB_FOLLOW）
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    root.setWindowInsetsAnimationCallback(new android.view.WindowInsetsAnimation.Callback(
                            android.view.WindowInsetsAnimation.Callback.DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                        @Override
                        public void onPrepare(android.view.WindowInsetsAnimation animation) {
                            try {
                                boolean ime = false;
                                try {
                                    ime = (animation.getTypeMask() & android.view.WindowInsets.Type.ime()) != 0;
                                } catch (Throwable ignored) {}
                                Logx.INSTANCE.add("[键盘动画] prepare t=" + android.os.SystemClock.uptimeMillis()
                                        + " ime类型=" + (ime ? "是" : "否"));
                                if (ime && KB_FOLLOW && imeWorks && !followBroken) {
                                    // 新动画打断延迟收尾
                                    kbLagTailing = false;
                                    try { root.removeCallbacks(kbLagTail); } catch (Throwable ignored) {}
                                    kbAnimating = true;
                                    animFrameCount = 0;
                                    animImeValues.clear();
                                    animCapLogged = false;
                                    animEndAt = 0L;
                                    animStartAt = android.os.SystemClock.uptimeMillis();
                                    kbLagMs = 0;
                                    kbSamples.clear();
                                    kbSamples.add(new long[] { animStartAt, kbPad });
                                    try { root.removeCallbacks(kbRecheck); } catch (Throwable ignored) {}
                                    try { root.removeCallbacks(kbAnimWatchdog); } catch (Throwable ignored) {}
                                    if (kbHoldLogActive) {
                                        try {
                                            Logx.INSTANCE.add("[键盘保持] 结束 t=" + animStartAt
                                                    + " 原因=跟随接管");
                                        } catch (Throwable ignored) {}
                                        kbHoldLogActive = false;
                                    }
                                    try { root.postDelayed(kbAnimWatchdog, 1000); } catch (Throwable ignored) {}
                                }
                            } catch (Throwable ignored) {}
                        }
                        @Override
                        public android.view.WindowInsetsAnimation.Bounds onStart(
                                android.view.WindowInsetsAnimation animation,
                                android.view.WindowInsetsAnimation.Bounds bounds) {
                            try {
                                boolean ime = false;
                                try {
                                    ime = (animation.getTypeMask() & android.view.WindowInsets.Type.ime()) != 0;
                                } catch (Throwable ignored) {}
                                Logx.INSTANCE.add("[键盘动画] start t=" + android.os.SystemClock.uptimeMillis()
                                        + " ime类型=" + (ime ? "是" : "否"));
                                if (ime && kbAnimating) {
                                    try {
                                        animTarget = bounds.getUpperBound().bottom;
                                    } catch (Throwable ignored) {
                                        animTarget = 0;
                                    }
                                    String imePkg = "?";
                                    try {
                                        String s = currentImeId();
                                        if (s.length() > 0) imePkg = s;
                                    } catch (Throwable ignored) {}
                                    try {
                                        Logx.INSTANCE.add("[键盘跟随] 开始 t=" + android.os.SystemClock.uptimeMillis()
                                                + " 起=" + kbPad + " 目标=" + animTarget
                                                + " 延迟=" + kbLagMs + " 输入法=" + imePkg);
                                    } catch (Throwable ignored) {}
                                }
                            } catch (Throwable ignored) {}
                            return bounds;
                        }
                        @Override
                        public android.view.WindowInsets onProgress(
                                android.view.WindowInsets insets,
                                java.util.List<android.view.WindowInsetsAnimation> runningAnimations) {
                            try {
                                if (kbAnimating && KB_FOLLOW && imeWorks && !followBroken) {
                                    int imeNow = 0;
                                    try {
                                        imeNow = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
                                    } catch (Throwable ignored) {}
                                    int gapBottom = 0;
                                    int screenH = screenHeightSafe();
                                    try {
                                        int[] loc = new int[2];
                                        root.getLocationOnScreen(loc);
                                        int rootBottom = loc[1] + root.getHeight();
                                        gapBottom = Math.max(0, screenH - rootBottom);
                                    } catch (Throwable ignored) {}
                                    int follow = Math.max(0, imeNow - gapBottom);
                                    int beforeCap = follow;
                                    if (animTarget > 0) {
                                        int cap = Math.max(0, animTarget - gapBottom);
                                        if (follow > cap) {
                                            follow = cap;
                                            if (!animCapLogged) {
                                                animCapLogged = true;
                                                try {
                                                    Logx.INSTANCE.add("[键盘跟随] 上限 原值=" + beforeCap
                                                            + " 上限=" + cap);
                                                } catch (Throwable ignored) {}
                                            }
                                        }
                                    }
                                    if (shouldSuppressKb(follow, screenH)) {
                                        follow = Math.min(follow, settledKb);
                                    }
                                    long now = android.os.SystemClock.uptimeMillis();
                                    kbSamples.add(new long[] { now, follow });
                                    animFrameCount++;
                                    try { animImeValues.add(imeNow); } catch (Throwable ignored) {}
                                    int lagged = sampleAt(now - kbLagMs);
                                    int pad = Math.max(follow, lagged);
                                    if (pad != kbPad) {
                                        kbPad = pad;
                                        updateWebViewTopMargin();
                                    }
                                    if (animFrameCount <= 3) {
                                        try {
                                            Logx.INSTANCE.add("[键盘跟随] 帧 imeNow=" + imeNow
                                                    + " pad=" + kbPad + " follow=" + follow);
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            } catch (Throwable ignored) {}
                            return insets;
                        }
                        @Override
                        public void onEnd(android.view.WindowInsetsAnimation animation) {
                            try {
                                boolean ime = false;
                                try {
                                    ime = (animation.getTypeMask() & android.view.WindowInsets.Type.ime()) != 0;
                                } catch (Throwable ignored) {}
                                Logx.INSTANCE.add("[键盘动画] end t=" + android.os.SystemClock.uptimeMillis()
                                        + " ime类型=" + (ime ? "是" : "否"));
                                if (ime && kbAnimating) {
                                    long now = android.os.SystemClock.uptimeMillis();
                                    int finalFollow = sampleLatest();
                                    kbSamples.add(new long[] { now, finalFollow });
                                    animEndAt = now;
                                    if (kbLagMs <= 0) {
                                        finishKbFollow("正常");
                                    } else {
                                        kbLagTailing = true;
                                        // 保持 kbAnimating=true，让 applyKeyboardInset 仍跳过
                                        try {
                                            root.postOnAnimation(kbLagTail);
                                        } catch (Throwable e) {
                                            try { root.postDelayed(kbLagTail, 16); } catch (Throwable ignored) {}
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
                    Logx.INSTANCE.add("[键盘动画] 已挂载");
                }
            } catch (Throwable ignored) {}
            // API 26–29 及旋转/分屏后重算键盘高度
            root.getViewTreeObserver().addOnGlobalLayoutListener(
                    new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override
                        public void onGlobalLayout() {
                            try {
                                if (Build.VERSION.SDK_INT >= 30) {
                                    applyKeyboardInset(lastIme);
                                } else {
                                    applyKeyboardInset(-1);
                                }
                            } catch (Throwable ignored) {}
                        }
                    });
        } catch (Throwable ignored) {}

        setupWebView();
        current = new WeakReference<ChatActivity>(this);

        boolean fromSettings = ACTION_SETTINGS.equals(getIntent().getAction());
        try {
            Logx.INSTANCE.add("启动：onCreate fromSettings=" + fromSettings);
        } catch (Throwable ignored) {}
        if (chatUrl.length() > 0) {
            loadChat();
        }
        if (chatUrl.length() == 0 || fromSettings) {
            showSettings();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyCallFlags(intent);
        processNtfRoomIntent(intent);
        capturePermIntent(intent);
        if (intent != null && ACTION_SETTINGS.equals(intent.getAction())) {
            try {
                Logx.INSTANCE.add("启动：onNewIntent 设置地址");
            } catch (Throwable ignored) {}
            showSettings();
        }
    }

    private void capturePermIntent(Intent intent) {
        if (intent == null) return;
        if ("com.phoneshare.app.PERM".equals(intent.getAction())) {
            pendingPerm = intent.getStringExtra("perm");
            try {
                Logx.INSTANCE.add("权限通知：被点击 kind=" + pendingPerm);
            } catch (Throwable ignored) {}
            intent.setAction(null);
            intent.removeExtra("perm");
        }
    }

    private void openPendingPerm() {
        String kind = pendingPerm;
        pendingPerm = null;
        if (kind == null || kind.length() == 0) return;
        try {
            Logx.INSTANCE.add("权限通知：开始跳转 kind=" + kind);
            if ("control".equals(kind)) {
                ControlHandler.INSTANCE.openSettings(this);
            } else if ("overlay".equals(kind)) {
                MarkOverlay.INSTANCE.openPermissionSettings(this);
            } else if ("appinfo".equals(kind)) {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            }
            Logx.INSTANCE.add("权限通知：跳转完成 kind=" + kind);
        } catch (Throwable e) {
            try { Logx.INSTANCE.add("权限通知：跳转失败 " + e.getMessage()); } catch (Throwable ignored) {}
            toast("无法打开设置，请到系统设置里手动开启");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        visible = true;
    }

    @Override
    protected void onStop() {
        super.onStop();
        visible = false;
        try {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                    | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        try { PollService.noteUserPresent(); } catch (Throwable ignored) {}
        super.onResume();
        resumed = true;
        try {
            KeyguardManager kg = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (kg == null || !kg.isKeyguardLocked()) {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                        | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            }
        } catch (Throwable ignored) {}
        Notifier.cancelCall(this); // 回到软件，来电界面已在网页里，停掉通知铃声
        try { Notifier.cancelRing(this); } catch (Throwable ignored) {}
        Notifier.cancelMsgs(this);
        try { PermNotifier.INSTANCE.clearIfGranted(this); } catch (Throwable ignored) {}
        if (pageLoaded) {
            maybeOpenFromNtf();
            flushNtfAcks();
        }
        if (settingsDialog != null && settingsDialog.isShowing()) {
            refreshPermButtons();
        }
        openPendingPerm();
        applyPendingWebLogout();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        // 共享期间不要 webView.onPause，避免采集/桥事件中断
        if (Build.VERSION.SDK_INT >= 21) {
            android.webkit.CookieManager.getInstance().flush();
        }
    }

    @Override
    public boolean dispatchTouchEvent(android.view.MotionEvent ev) {
        try {
            int act = ev.getActionMasked();
            if (act == android.view.MotionEvent.ACTION_DOWN) {
                long t0 = android.os.SystemClock.uptimeMillis();
                boolean holding = false;
                try {
                    holding = kbPad > 0 && hideAt > 0L
                            && (t0 - hideAt) < KB_HOLD_MS;
                } catch (Throwable ignored) {}
                int wh = 0;
                try { if (webView != null) wh = webView.getHeight(); } catch (Throwable ignored) {}
                Logx.INSTANCE.add("[点击] DOWN t=" + t0
                        + " x=" + (int) ev.getRawX() + " y=" + (int) ev.getRawY()
                        + " ime=" + lastIme + " kbPad=" + kbPad
                        + " 保持中=" + (holding ? "是" : "否")
                        + " webView高=" + wh);
                final long downT = t0;
                try {
                    touchDiagHandler.postDelayed(new Runnable() {
                        @Override public void run() {
                            try {
                                long t1 = android.os.SystemClock.uptimeMillis();
                                boolean wf = false;
                                boolean ia = false;
                                boolean at = false;
                                try {
                                    if (webView != null) {
                                        wf = webView.hasFocus();
                                        android.view.inputmethod.InputMethodManager imm =
                                                (android.view.inputmethod.InputMethodManager)
                                                        getSystemService(INPUT_METHOD_SERVICE);
                                        if (imm != null) {
                                            ia = imm.isActive(webView);
                                            at = imm.isAcceptingText();
                                        }
                                    }
                                } catch (Throwable ignored) {}
                                Logx.INSTANCE.add("[点击后400ms] t=" + t1
                                        + " ime=" + lastIme + " kbPad=" + kbPad
                                        + " webFocus=" + wf
                                        + " imeActive=" + ia
                                        + " accepting=" + at);
                            } catch (Throwable ignored) {}
                        }
                    }, 400);
                } catch (Throwable ignored) {}
            } else if (act == android.view.MotionEvent.ACTION_CANCEL) {
                long t0 = android.os.SystemClock.uptimeMillis();
                Logx.INSTANCE.add("[点击] CANCEL t=" + t0
                        + " x=" + (int) ev.getRawX() + " y=" + (int) ev.getRawY());
            }
        } catch (Throwable ignored) {}
        return super.dispatchTouchEvent(ev);
    }

    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        try {
            if (event != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK) {
                int a = event.getAction();
                if (a == android.view.KeyEvent.ACTION_DOWN || a == android.view.KeyEvent.ACTION_UP) {
                    long t0 = android.os.SystemClock.uptimeMillis();
                    Logx.INSTANCE.add("[返回键] t=" + t0
                            + " action=" + (a == android.view.KeyEvent.ACTION_DOWN ? "DOWN" : "UP")
                            + " ime=" + lastIme + " kbPad=" + kbPad);
                }
            }
        } catch (Throwable ignored) {}
        return super.dispatchKeyEvent(event);
    }

    @Override
    public void onBackPressed() {
        try { Logx.INSTANCE.add("[返回键] 回调 t=" + android.os.SystemClock.uptimeMillis()); } catch (Throwable ignored) {}
        if (customView != null) {
            chrome.onHideCustomView();
            return;
        }
        if (!appBackOn) {
            legacyBack();
            return;
        }
        final boolean[] done = {false};
        final Runnable fallback = () -> {
            if (!done[0]) {
                done[0] = true;
                legacyBack();
            }
        };
        webView.evaluateJavascript(
                "(function(){try{return window.__appBack?window.__appBack():null}catch(e){return null}})()",
                value -> {
                    if (done[0]) return;
                    done[0] = true;
                    // false / null / 报错：页面没有可关的层
                    if (!"true".equals(value)) legacyBack();
                });
        webView.postDelayed(fallback, 800);
    }

    private void legacyBack() {
        if (isFinishing()) return;
        if (webView.canGoBack()) webView.goBack();
        else moveTaskToBack(true);
    }

    /** 供 RemoteLogout 在主线程调用 */
    void runHostLogoutJs() {
        if (webView == null) return;
        webView.evaluateJavascript(
                "try{window.hostLogout&&window.hostLogout()}catch(e){}",
                null);
    }

    private void applyPendingWebLogout() {
        try {
            if (prefs == null) prefs = getSharedPreferences("app_prefs", MODE_PRIVATE);
            if (!prefs.getBoolean("pending_web_logout", false)) return;
            prefs.edit().putBoolean("pending_web_logout", false).apply();
            runHostLogoutJs();
            Logx.INSTANCE.add("退出登录：已通知网页（pending）");
        } catch (Throwable ignored) {}
    }

    @Override
    protected void onDestroy() {
        if (current != null && current.get() == this) {
            current = null;
        }
        if (isFinishing()) {
            try {
                if (NativeShare.INSTANCE.isCapturing()) {
                    NativeShare.INSTANCE.stop("system", true);
                }
            } catch (Throwable ignored) {}
            try {
                if (shareBridge != null) shareBridge.release();
                if (nativeLan != null) nativeLan.release();
                if (nativeRelay != null) nativeRelay.release();
            } catch (Throwable ignored) {}
        }
        super.onDestroy();
        if (webView != null) {
            root.removeView(webView);
            webView.destroy();
        }
    }

    // 按 Home 键或切换应用时：正在全屏看视频 / 正在通话，则进入画中画
    @Override
    public void onUserLeaveHint() {
        super.onUserLeaveHint();
        if (Build.VERSION.SDK_INT >= 26 && (customView != null || inCall)
                && !isInPictureInPictureMode()) {
            enterPip();
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode);
        if (isInPictureInPictureMode) {
            setImmersiveMode(true);
        } else if (customView == null) {
            setImmersiveMode(false);
        }
    }

    /** 进入画中画：通话时是竖屏小窗（9:16），全屏播放视频时是横屏（16:9） */
    @TargetApi(26)
    private void enterPip() {
        try {
            if (!getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
                toast("这台手机不支持画中画");
                return;
            }
            // 通话时先让聊天页把通话层恢复成全屏，小窗里才能看到视频
            runJs("window.__pipPrep&&window.__pipPrep()");
            Rational ratio = (inCall && customView == null) ? new Rational(9, 16) : new Rational(16, 9);
            PictureInPictureParams params = new PictureInPictureParams.Builder()
                    .setAspectRatio(ratio)
                    .build();
            enterPictureInPictureMode(params);
        } catch (Exception e) {
        }
    }

    // ---------------------------------------------------------------- 通知设置入口

    private TextView linkBtn(String text, final String chId) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(0xFF2D7FF9);
        b.setTextSize(15);
        b.setPadding(0, dp(8), dp(20), dp(8));
        b.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openChannelSettings(chId);
            }
        });
        return b;
    }

    /** 跳到系统里这个软件的某个通知类别设置页（声音、振动、横幅都在那里改） */
    private void openChannelSettings(String chId) {
        try {
            Intent it;
            if (Build.VERSION.SDK_INT >= 26) {
                it = new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS);
                it.putExtra(Settings.EXTRA_CHANNEL_ID, chId);
                it.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            } else {
                it = new Intent("android.settings.APP_NOTIFICATION_SETTINGS");
                it.putExtra("app_package", getPackageName());
                it.putExtra("app_uid", getApplicationInfo().uid);
            }
            startActivity(it);
        } catch (Throwable e) {
            try {
                Intent it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                it.setData(Uri.parse("package:" + getPackageName()));
                startActivity(it);
            } catch (Throwable e2) {
                toast("打不开系统设置，请手动去 设置→应用→通知");
            }
        }
    }

    // ---------------------------------------------------------------- 系统通知

    /** 网页转来的通知：消息走统一渠道，来电用来电样式 */
    private void showSysNotification(String title, String body, String tag) {
        try {
            if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return;
            if ("vcall".equals(tag)) {
                Notifier.showCall(this, title, body);
            } else {
                Notifier.showMsg(this, title, body, tag);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 按设置开启 / 关闭后台消息提醒（前台服务，通知栏会常驻一条小通知） */
    private void applyBg() {
        try {
            Intent sv = new Intent(this, PollService.class);
            if (prefs.getBoolean("bg_on", true)) {
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(sv);
                } else {
                    startService(sv);
                }
            } else {
                stopService(sv);
            }
        } catch (Throwable ignored) {
        }
    }


    private void processNtfRoomIntent(Intent it) {
        if (it == null) return;
        int room = it.getIntExtra("ntf_room", 0);
        if (room > 0) {
            pendingNtfRoom = room;
            it.removeExtra("ntf_room");
            setIntent(it);
        }
    }

    private void maybeOpenFromNtf() {
        if (pendingNtfRoom <= 0) return;
        if (!pageLoaded) return;
        final int room = pendingNtfRoom;
        pendingNtfRoom = 0;
        String js = "(function t(n){ if (typeof openFromNtf === 'function') { openFromNtf({room: "
                + room + "}); } else if (n > 0) { setTimeout(function(){ t(n-1); }, 500); } })(10);";
        runJs(js);
    }

    private void flushNtfAcks() {
        if (!pageLoaded) return;
        try {
            SharedPreferences st = getSharedPreferences("bg_state", MODE_PRIVATE);
            String rings = st.getString("ring_ack", "");
            String ntfs = st.getString("ntf_ack", "");
            boolean clearRing = false, clearNtf = false;
            if (rings != null && rings.length() > 0) {
                String[] parts = rings.split(",");
                for (String p : parts) {
                    p = p.trim();
                    if (p.length() == 0) continue;
                    String js = "(function t(n){ if (typeof ringAck === 'function') { ringAck("
                            + JSONObject.quote(p) + "); } else if (n > 0) { setTimeout(function(){ t(n-1); }, 500); } })(10);";
                    runJs(js);
                }
                clearRing = true;
            }
            if (ntfs != null && ntfs.length() > 0) {
                String[] parts = ntfs.split(",");
                for (String p : parts) {
                    p = p.trim();
                    if (p.length() == 0) continue;
                    String js = "(function t(n){ if (typeof ntfAck === 'function') { ntfAck("
                            + JSONObject.quote(p) + "); } else if (n > 0) { setTimeout(function(){ t(n-1); }, 500); } })(10);";
                    runJs(js);
                }
                clearNtf = true;
            }
            if (clearRing || clearNtf) {
                SharedPreferences.Editor ed = st.edit();
                if (clearRing) ed.putString("ring_ack", "");
                if (clearNtf) ed.putString("ntf_ack", "");
                ed.apply();
            }
        } catch (Throwable ignored) {}
    }

    /** 点来电通知进来且当前仍锁屏时，才允许在锁屏上显示；解锁后由 onResume/onStop 清掉标志。 */
    private void applyCallFlags(Intent it) {
        if (it != null && it.getBooleanExtra("call", false)) {
            try {
                KeyguardManager kg = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
                if (kg != null && kg.isKeyguardLocked()) {
                    getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
                }
            } catch (Throwable ignored) {}
        }
    }


    private void maybeShowSplash() {
        try {
            File f = SplashStore.INSTANCE.file(this);
            if (f == null || !f.isFile()) return;
            android.graphics.Bitmap bmp = SplashStore.INSTANCE.decodeForDisplay(this);
            if (bmp == null) return;
            splashView = new ImageView(this);
            splashView.setImageBitmap(bmp);
            splashView.setScaleType(ImageView.ScaleType.CENTER_CROP);
            splashView.setClickable(false);
            splashView.setFocusable(false);
            root.addView(splashView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            splashShown = true;
            splashRemoved = false;
            // 启动图期间按沉浸布局，避免页面 edge(true) 后跳一下
            try {
                if (Build.VERSION.SDK_INT >= 21) {
                    getWindow().setStatusBarColor(Color.TRANSPARENT);
                }
                if (Build.VERSION.SDK_INT >= 19) {
                    int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
                    if (Build.VERSION.SDK_INT >= 23 && lightIcons) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                    getWindow().getDecorView().setSystemUiVisibility(flags);
                }
                if (Build.VERSION.SDK_INT >= 28) {
                    try {
                        android.view.WindowManager.LayoutParams lpw = getWindow().getAttributes();
                        if (Build.VERSION.SDK_INT >= 30) {
                            lpw.layoutInDisplayCutoutMode =
                                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                        } else {
                            lpw.layoutInDisplayCutoutMode =
                                    android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                        }
                        getWindow().setAttributes(lpw);
                    } catch (Throwable ignored2) {}
                }
                updateWebViewTopMargin();
            } catch (Throwable ignored) {}
            splashHandler.postDelayed(new Runnable() {
                @Override public void run() { removeSplash(true); }
            }, 10000);
        } catch (Throwable ignored) {
        }
    }

    private void removeSplash(boolean animated) {
        if (splashRemoved) return;
        splashRemoved = true;
        final ImageView v = splashView;
        if (v == null) {
            restoreAfterSplash();
            return;
        }
        if (!animated) {
            try { root.removeView(v); } catch (Throwable ignored) {}
            try { v.setImageDrawable(null); } catch (Throwable ignored) {}
            splashView = null;
            restoreAfterSplash();
            return;
        }
        try {
            AlphaAnimation a = new AlphaAnimation(1f, 0f);
            a.setDuration(300);
            a.setAnimationListener(new Animation.AnimationListener() {
                @Override public void onAnimationStart(Animation animation) {}
                @Override public void onAnimationRepeat(Animation animation) {}
                @Override public void onAnimationEnd(Animation animation) {
                    try { root.removeView(v); } catch (Throwable ignored) {}
                    try { v.setImageDrawable(null); } catch (Throwable ignored) {}
                    if (splashView == v) splashView = null;
                    restoreAfterSplash();
                }
            });
            v.startAnimation(a);
        } catch (Throwable t) {
            try { root.removeView(v); } catch (Throwable ignored) {}
            try { v.setImageDrawable(null); } catch (Throwable ignored) {}
            splashView = null;
            restoreAfterSplash();
        }
    }

    /** 启动图撤掉后恢复页面真实的 edgeOn 状态 */
    private void restoreAfterSplash() {
        try {
            applyEdge();
            updateWebViewTopMargin();
            pushSatCss();
        } catch (Throwable ignored) {}
    }

    // ---------------------------------------------------------------- WebView 设置

    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setSupportMultipleWindows(true);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        if (Build.VERSION.SDK_INT >= 17) {
            s.setMediaPlaybackRequiresUserGesture(false);
        }

        webView.addJavascriptInterface(new HostBridge(), "HostBridge");
        webView.addJavascriptInterface(new AppBackBridge(), "AppBack");
        shareBridge = new ShareBridge(this, webView, new ShareBridge.HostsProvider() {
            @Override
            public java.util.Set<String> allowedHosts() {
                java.util.HashSet<String> s = new java.util.HashSet<String>();
                if (chatHost.length() > 0) s.add(chatHost);
                if (videoHost.length() > 0) s.add(videoHost);
                // 设置里填的视频页域名也放行（不依赖是否已点过通话）
                String vh = hostOf(videoUrl);
                if (vh.length() > 0) s.add(vh);
                synchronized (runtimeHosts) { s.addAll(runtimeHosts); }
                return s;
            }
        });
        webView.addJavascriptInterface(shareBridge, "AndroidShare");
        if (shareBridge != null) shareBridge.setMainUrl(chatUrl);
        nativeLan = new NativeLan(this, webView, new NativeLan.HostsProvider() {
            @Override
            public java.util.Set<String> allowedHosts() {
                java.util.HashSet<String> s = new java.util.HashSet<String>();
                if (chatHost.length() > 0) s.add(chatHost);
                if (videoHost.length() > 0) s.add(videoHost);
                String vh = hostOf(videoUrl);
                if (vh.length() > 0) s.add(vh);
                synchronized (runtimeHosts) { s.addAll(runtimeHosts); }
                return s;
            }
        });
        webView.addJavascriptInterface(nativeLan, "NativeLan");
        if (nativeLan != null) nativeLan.setMainUrl(chatUrl);
        nativeRelay = new NativeRelay(this, webView, new NativeLan.HostsProvider() {
            @Override
            public java.util.Set<String> allowedHosts() {
                java.util.HashSet<String> s = new java.util.HashSet<String>();
                if (chatHost.length() > 0) s.add(chatHost);
                if (videoHost.length() > 0) s.add(videoHost);
                String vh = hostOf(videoUrl);
                if (vh.length() > 0) s.add(vh);
                synchronized (runtimeHosts) { s.addAll(runtimeHosts); }
                return s;
            }
        }, nativeLan);
        webView.addJavascriptInterface(nativeRelay, "NativeRelay");
        if (nativeRelay != null) nativeRelay.setMainUrl(chatUrl);

        try {
            if (Build.VERSION.SDK_INT >= 26) {
                webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
            }
        } catch (Throwable ignored) {
        }

        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimetype, long contentLength) {
                fetchAndSave(url, contentDisposition, mimetype);
            }
        });

        chrome = new AppChrome();
        webView.setWebViewClient(new AppClient());
        webView.setWebChromeClient(chrome);
        String wvv = "?";
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                android.content.pm.PackageInfo pi = WebView.getCurrentWebViewPackage();
                wvv = pi == null ? "null" : (pi.packageName + " " + pi.versionName);
            }
        } catch (Throwable ignored) {}
        try {
            Logx.INSTANCE.add("env sdk=" + Build.VERSION.SDK_INT + " wv=" + wvv
                    + " brand=" + Build.MANUFACTURER + " model=" + Build.MODEL);
        } catch (Throwable ignored) {}
    }

    private void loadChat() {
        if (chatUrl.length() > 0) {
            webView.loadUrl(chatUrl);
        }
    }

    private void runJs(String js) {
        if (Build.VERSION.SDK_INT >= 19) {
            webView.evaluateJavascript(js, null);
        } else {
            webView.loadUrl("javascript:" + js);
        }
    }

    // ---------------------------------------------------------------- 网址判断

    private void noteRuntimeHost(String url) {
        String h = hostOf(url);
        if (h.length() == 0) return;
        String ch = chatHost;
        String vh = videoHost.length() > 0 ? videoHost : hostOf(videoUrl);
        if (sameSiteHost(h, ch) || sameSiteHost(h, vh)) {
            runtimeHosts.add(h);
        }
    }

    private static boolean sameSiteHost(String host, String allowed) {
        if (host == null || allowed == null || host.length() == 0 || allowed.length() == 0) return false;
        host = host.toLowerCase(Locale.ROOT);
        allowed = allowed.toLowerCase(Locale.ROOT);
        if (host.equals(allowed)) return true;
        // 仅允许 host 是 allowed 的子域，不反向、不按末两段模糊匹配
        if (host.endsWith("." + allowed)) return true;
        return false;
    }

    private static String hostOf(String url) {
        try {
            String h = Uri.parse(url).getHost();
            return h == null ? "" : h.toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return "";
        }
    }

    /** 补全 https://，并确认能解析出域名；不合格返回空字符串 */
    private static String normalizeUrl(CharSequence in) {
        String s = in == null ? "" : in.toString().trim();
        if (s.length() == 0) return "";
        String low = s.toLowerCase(Locale.ROOT);
        if (!low.startsWith("http://") && !low.startsWith("https://")) {
            s = "https://" + s;
        }
        return hostOf(s).length() == 0 ? "" : s;
    }

    private boolean hostAllowed(String host) {
        if (host == null || host.length() == 0) return false;
        host = host.toLowerCase(Locale.ROOT);
        if (host.equals(chatHost)) return true;
        return videoHost.length() > 0 && host.equals(videoHost);
    }

    private void openExternal(String url) {
        try {
            Uri u = Uri.parse(url);
            String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            // 不允许 intent:、file:、content: 这类可能被滥用的地址
            if (sc.equals("intent") || sc.equals("file") || sc.equals("content") || sc.length() == 0) {
                return;
            }
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (Exception e) {
            toast("没有可以打开这个链接的应用");
        }
    }

    private void toast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(ChatActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    // ---------------------------------------------------------------- 设置弹窗

    private void refreshPermButtons() {
        if (btnControlPerm != null) {
            boolean en = ControlHandler.INSTANCE.serviceEnabled();
            btnControlPerm.setText(en ? "控制权限·无障碍（已开启）" : "控制权限·无障碍（未开启，点此开启）");
        }
        if (btnOverlayPerm != null) {
            boolean ov = MarkOverlay.INSTANCE.canDraw(this);
            btnOverlayPerm.setText(ov ? "悬浮标记权限（已授权）" : "悬浮标记权限（未授权，点此开启）");
        }
    }

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) return;
        final boolean first = chatUrl.length() == 0;

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(20);
        box.setPadding(p, dp(8), p, 0);

        TextView t1 = new TextView(this);
        t1.setText("聊天网址（留空则使用内置地址）");
        box.addView(t1);
        final EditText e1 = new EditText(this);
        e1.setHint("https://chat.example.com");
        e1.setSingleLine(true);
        e1.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        e1.setText(chatUrl);
        box.addView(e1);

        TextView t2 = new TextView(this);
        t2.setText("\n视频页网址（可留空）\n填写后，视频使用这里的网址；留空则使用聊天脚本里设置的默认网址。");
        box.addView(t2);
        final EditText e2 = new EditText(this);
        e2.setHint("https://video.example.com（可留空）");
        e2.setSingleLine(true);
        e2.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        e2.setText(videoUrl);
        box.addView(e2);

        final CheckBox cbPoster = new CheckBox(this);
        cbPoster.setText("视频未接通时显示播放图标（默认关闭：显示纯黑）");
        cbPoster.setChecked(prefs.getBoolean("show_poster", false));
        box.addView(cbPoster);

        TextView t3 = new TextView(this);
        t3.setText("\n通知提醒（声音、振动、横幅在系统设置页里改）");
        box.addView(t3);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(linkBtn("消息通知设置", Notifier.CH_MSG));
        row.addView(linkBtn("来电设置", Notifier.CH_CALL));
        box.addView(row);

        final CheckBox cbBg = new CheckBox(this);
        cbBg.setText("后台消息提醒（通知栏会常驻一条小通知）");
        cbBg.setChecked(prefs.getBoolean("bg_on", true));
        box.addView(cbBg);


        TextView permTitle = new TextView(this);
        permTitle.setText("共享与控制权限");
        permTitle.setTextSize(14f);
        box.addView(permTitle);

        btnControlPerm = new android.widget.Button(this);
        btnControlPerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ControlHandler.INSTANCE.openSettings(ChatActivity.this);
            }
        });
        box.addView(btnControlPerm);

        btnOverlayPerm = new android.widget.Button(this);
        btnOverlayPerm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                MarkOverlay.INSTANCE.openPermissionSettings(ChatActivity.this);
            }
        });
        box.addView(btnOverlayPerm);

        TextView permTip = new TextView(this);
        permTip.setText("安卓13以上通过浏览器/Release安装的应用，开启无障碍前请先到「应用信息 → 右上角 ⋮ → 允许受限制的设置」。");
        permTip.setTextSize(12f);
        box.addView(permTip);

        android.widget.Button btnAppInfo = new android.widget.Button(this);
        btnAppInfo.setText("打开应用信息");
        btnAppInfo.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Throwable ignored) {}
            }
        });
        box.addView(btnAppInfo);

        refreshPermButtons();

        android.widget.Button btnIcon = new android.widget.Button(this);
        btnIcon.setText("更换图标");
        btnIcon.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                IconSwitcher.show(ChatActivity.this);
            }
        });
        box.addView(btnIcon);

        android.widget.Button btnLan = new android.widget.Button(this);
        btnLan.setText("局域网测试（调试）");
        btnLan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(ChatActivity.this, LanTestActivity.class));
            }
        });
        box.addView(btnLan);

        android.widget.Button btnShare = new android.widget.Button(this);
        btnShare.setText("独立共享模式");
        btnShare.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(ChatActivity.this, MainActivity.class));
            }
        });
        box.addView(btnShare);

        final AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("设置")
                .setView(wrapScroll(box))
                .setPositiveButton("保存", null)
                .setNegativeButton("取消", null)
                .setCancelable(!first)
                .create();
        settingsDialog = d;

        d.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface di) {
                d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String u = normalizeUrl(e1.getText());
                        if (u.length() == 0) u = normalizeUrl(DEFAULT_CHAT_URL);
                        if (u.length() == 0) {
                            toast("请输入正确的聊天网址");
                            return;
                        }
                        String oldChat = chatUrl;
                        String oldVideo = videoUrl;
                        boolean oldBg = prefs.getBoolean("bg_on", true);
                        // 视频网址：填了就用填的；留空 = 使用聊天脚本里的默认网址
                        videoUrl = normalizeUrl(e2.getText());
                        chatUrl = u;
                        chatHost = hostOf(u);
                        videoHost = hostOf(videoUrl);
                        if (chatHost.length() > 0) runtimeHosts.add(chatHost);
                        if (videoHost.length() > 0) runtimeHosts.add(videoHost);
                        prefs.edit().putString("chat_url", chatUrl).putString("video_url", videoUrl)
                                .putBoolean("show_poster", cbPoster.isChecked())
                                .putBoolean("bg_on", cbBg.isChecked()).apply();

                        boolean addrChanged = !chatUrl.equals(oldChat) || !videoUrl.equals(oldVideo);
                        boolean bgChanged = cbBg.isChecked() != oldBg;
                        if (bgChanged) applyBg();
                        d.dismiss();
                        boolean busy = inCall
                                || NativeShare.INSTANCE.isCapturing()
                                || (nativeLan != null && nativeLan.isBusy())
                                || (nativeRelay != null && nativeRelay.isBusy());
                        boolean willReload = false;
                        if (!addrChanged) {
                            toast("已保存");
                        } else if (!busy) {
                            willReload = true;
                            loadChat();
                        } else {
                            new AlertDialog.Builder(ChatActivity.this)
                                    .setTitle("重新加载聊天页？")
                                    .setMessage("地址已更改，重新加载会中断当前的通话、共享或传输。现在重新加载吗？")
                                    .setPositiveButton("重新加载", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int which) {
                                            loadChat();
                                        }
                                    })
                                    .setNegativeButton("稍后", new DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(DialogInterface dialog, int which) {
                                            toast("新地址将在下次打开聊天页时生效");
                                        }
                                    })
                                    .show();
                        }
                        try {
                            Logx.INSTANCE.add("设置保存：chat/video变化=" + addrChanged
                                    + "、bg变化=" + bgChanged + "、是否重载=" + willReload);
                        } catch (Throwable ignored) {}
                    }
                });
                d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        if (first) {
                            finish();
                        } else {
                            d.dismiss();
                        }
                    }
                });
            }
        });
        d.show();
    }

    private View wrapScroll(View v) {
        ScrollView sv = new ScrollView(this);
        sv.addView(v);
        return sv;
    }

    // ---------------------------------------------------------------- 打不开时的页面

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    private void showError(String failingUrl, String desc) {
        String btn = "display:inline-block;margin:8px;padding:10px 22px;border-radius:8px;"
                + "background:#2d7ff9;color:#fff;text-decoration:none;font-size:16px";
        String html = "<html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'></head>"
                + "<body style='font-family:sans-serif;padding:40px 24px;text-align:center'>"
                + "<h3>无法打开页面</h3>"
                + "<p style='color:#666;word-break:break-all'>" + esc(failingUrl) + "</p>"
                + "<p style='color:#999'>" + esc(desc) + "</p>"
                + "<p><a href='native://retry' style='" + btn + "'>重试</a>"
                + "<a href='native://settings' style='" + btn + "'>修改地址</a></p>"
                + "</body></html>";
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    // ---------------------------------------------------------------- WebViewClient

    private boolean handleNav(String url, boolean isMain) {
        if (url == null) return false;
        if (url.startsWith("native://")) {
            if (isMain) {
                if (url.equals("native://settings")) showSettings();
                else if (url.equals("native://retry")) loadChat();
            }
            return true;
        }
        if (!isMain) return false; // 页面内嵌的视频等子页面，不拦截

        Uri u = Uri.parse(url);
        String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
        if (sc.equals("http") || sc.equals("https")) {
            if (hostAllowed(u.getHost())) return false;
            openExternal(url);
            return true;
        }
        if (sc.equals("about") || sc.equals("data") || sc.equals("blob") || sc.equals("javascript")) {
            return false;
        }
        openExternal(url); // mailto:、tel: 等交给系统
        return true;
    }

    private class AppClient extends WebViewClient {
        @SuppressWarnings("deprecation")
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return handleNav(url, true);
        }

        @TargetApi(24)
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return handleNav(request.getUrl().toString(), request.isForMainFrame());
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            try {
                if (request == null || localMedia == null) {
                    return super.shouldInterceptRequest(view, request);
                }
                if (!"GET".equalsIgnoreCase(request.getMethod())) {
                    return super.shouldInterceptRequest(view, request);
                }
                Uri u = request.getUrl();
                if (u == null) return super.shouldInterceptRequest(view, request);
                String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                if (!"https".equals(scheme)) return super.shouldInterceptRequest(view, request);
                String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
                String ch = chatHost == null ? "" : chatHost.toLowerCase(Locale.ROOT);
                if (ch.length() == 0 || !host.equals(ch)) {
                    return super.shouldInterceptRequest(view, request);
                }
                String path = u.getPath() == null ? "" : u.getPath();
                if (!path.startsWith("/__local/")) {
                    return super.shouldInterceptRequest(view, request);
                }
                String key = path.substring("/__local/".length());
                try {
                    key = java.net.URLDecoder.decode(key, "UTF-8");
                } catch (Throwable ignored) {}
                String range = null;
                try {
                    Map<String, String> hdrs = request.getRequestHeaders();
                    if (hdrs != null) {
                        for (Map.Entry<String, String> e : hdrs.entrySet()) {
                            if (e.getKey() != null && e.getKey().equalsIgnoreCase("Range")) {
                                range = e.getValue();
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                return localMedia.serveLocal(key, range);
            } catch (Throwable t) {
                return super.shouldInterceptRequest(view, request);
            }
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
            noteCurHost(url);
            // 启动图还在时保持；聊天 host 恢复上次沉浸；其它页重置
            if (splashShown && !splashRemoved) {
                // keep
            } else {
                try {
                    String host = hostOf(url != null ? url : "");
                    String chatH = hostOf(chatUrl != null ? chatUrl : "");
                    Logx.INSTANCE.add("[沉浸] 页面开始 host=" + host
                            + " edge=" + edgeOn + " light=" + lightIcons);
                    if (chatH.length() > 0 && host.equals(chatH)) {
                        boolean wantEdge = prefs.getBoolean("edge_last", false);
                        boolean wantLight = prefs.getBoolean("light_last", false);
                        if (edgeOn != wantEdge || lightIcons != wantLight) {
                            edgeOn = wantEdge;
                            lightIcons = wantLight;
                            try { applyEdge(); } catch (Throwable ignored) {}
                        }
                    } else {
                        if (edgeOn || lightIcons) {
                            edgeOn = false;
                            lightIcons = false;
                            try { applyEdge(); } catch (Throwable ignored) {}
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (shareBridge != null) shareBridge.setMainUrl(url);
            if (nativeLan != null) nativeLan.setMainUrl(url);
            if (nativeRelay != null) nativeRelay.setMainUrl(url);
            webView.setKeepScreenOn(false);
            inCall = false;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            noteCurHost(url);
            if (splashShown && !splashRemoved) {
                removeSplash(true);
            }
            try { pushSatCss(); } catch (Throwable ignored) {}
            if (shareBridge != null) shareBridge.setMainUrl(url);
            if (nativeLan != null) nativeLan.setMainUrl(url);
            if (nativeRelay != null) nativeRelay.setMainUrl(url);
            noteRuntimeHost(url);
            runJs(HOOK_JS);
            runJs("window.__vurl=" + JSONObject.quote(videoUrl) + ";");
            runJs(NOTIFY_JS);
            runJs(PROBE_JS);
            runJs(SHIM_JS);
            applyPendingWebLogout();
            pageLoaded = true;
            maybeOpenFromNtf();
            flushNtfAcks();
        }

        @Override
        public void doUpdateVisitedHistory(WebView view, String url, boolean isReload) {
            super.doUpdateVisitedHistory(view, url, isReload);
            if (shareBridge != null) shareBridge.setMainUrl(url);
            if (nativeLan != null) nativeLan.setMainUrl(url);
            if (nativeRelay != null) nativeRelay.setMainUrl(url);
        }

        @TargetApi(23)
        @Override
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            if (request.isForMainFrame()) {
                showError(request.getUrl().toString(), String.valueOf(error.getDescription()));
            }
        }

        @SuppressWarnings("deprecation")
        @Override
        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            if (Build.VERSION.SDK_INT < 23) {
                showError(failingUrl, description);
            }
        }
    }

    // ---------------------------------------------------------------- WebChromeClient

    private class AppChrome extends WebChromeClient {

        // 视频还没画面时，WebView 默认会画一个播放图标；默认改成透明（显示页面自己的纯黑背景）
        @Override
        public Bitmap getDefaultVideoPoster() {
            if (prefs.getBoolean("show_poster", false)) return super.getDefaultVideoPoster();
            return Bitmap.createBitmap(50, 50, Bitmap.Config.ARGB_8888);
        }

        @TargetApi(21)
        @Override
        public void onPermissionRequest(final PermissionRequest request) {
            String host = request.getOrigin() == null ? "" : request.getOrigin().getHost();
            if (!hostAllowed(host)) {
                request.deny();
                return;
            }
            if (pendingMedia != null) {
                pendingMedia.deny();
                pendingMedia = null;
            }
            List<String> res = new ArrayList<String>();
            List<String> missing = new ArrayList<String>();
            for (String r : request.getResources()) {
                if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r)) {
                    res.add(r);
                    if (!has(Manifest.permission.CAMERA)) missing.add(Manifest.permission.CAMERA);
                } else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) {
                    res.add(r);
                    if (!has(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO);
                }
            }
            if (res.isEmpty()) {
                request.deny();
                return;
            }
            if (missing.isEmpty()) {
                finishGrant(request, res);
            } else {
                pendingMedia = request;
                pendingMediaRes = res;
                ActivityCompat.requestPermissions(ChatActivity.this,
                        missing.toArray(new String[0]), REQ_MEDIA);
            }
        }

        @TargetApi(21)
        @Override
        public void onPermissionRequestCanceled(PermissionRequest request) {
            if (pendingMedia == request) {
                pendingMedia = null;
                pendingMediaRes = null;
            }
        }

        @TargetApi(21)
        @Override
        public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams params) {
            try {
                Logx.INSTANCE.add("fileChooser enter mode=" + params.getMode()
                        + " accept=" + java.util.Arrays.toString(params.getAcceptTypes())
                        + " cbPrevNull=" + (fileCb == null));
            } catch (Throwable ignored) {}
            if (fileCb != null) {
                fileCb.onReceiveValue(null);
            }
            fileCb = cb;
            try {
                Intent ci = params.createIntent();
                try {
                    Logx.INSTANCE.add("fileChooser intent action=" + ci.getAction()
                            + " type=" + ci.getType()
                            + " multi=" + ci.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false));
                } catch (Throwable ignored) {}
                startActivityForResult(ci, REQ_FILE);
                try { Logx.INSTANCE.add("fileChooser started"); } catch (Throwable ignored) {}
            } catch (Exception e) {
                try { Logx.INSTANCE.add("fileChooser fail: " + e); } catch (Throwable ignored) {}
                fileCb = null;
                cb.onReceiveValue(null);
                toast("无法打开文件选择器");
            }
            return true;
        }

        @Override
        public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
            try {
                String s = String.valueOf(m.message());
                boolean probe = s.startsWith("[probe]");
                boolean bad = m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR
                        || m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.WARNING;
                if (probe || bad) {
                    String src = String.valueOf(m.sourceId());
                    if (src.length() > 40) src = "…" + src.substring(src.length() - 40);
                    String line = (probe ? "" : "console[" + m.messageLevel() + "] ") + s
                            + (probe ? "" : "  @" + src + ":" + m.lineNumber());
                    Logx.INSTANCE.add(line.length() > 400 ? line.substring(0, 400) : line);
                }
            } catch (Throwable ignored) {}
            return super.onConsoleMessage(m);
        }

        // 网页里的新窗口（target=_blank / window.open）一律交给系统浏览器，不替换聊天页
        @Override
        public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
            WebView temp = new WebView(ChatActivity.this);
            temp.setWebViewClient(new WebViewClient() {
                private void go(WebView v, String url) {
                    if (url != null && !url.equals("about:blank")) {
                        openExternal(url);
                        v.stopLoading();
                        v.destroy();
                    }
                }

                @SuppressWarnings("deprecation")
                @Override
                public boolean shouldOverrideUrlLoading(WebView v, String url) {
                    go(v, url);
                    return true;
                }

                @Override
                public void onPageStarted(WebView v, String url, Bitmap favicon) {
                    go(v, url);
                }
            });
            WebView.WebViewTransport t = (WebView.WebViewTransport) resultMsg.obj;
            t.setWebView(temp);
            resultMsg.sendToTarget();
            return true;
        }

        @Override
        public void onShowCustomView(View v, CustomViewCallback cb) {
            if (customView != null) {
                cb.onCustomViewHidden();
                return;
            }
            customView = v;
            customCb = cb;
            webView.setVisibility(View.GONE);
            root.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            setImmersiveMode(true);
        }

        @Override
        public void onHideCustomView() {
            if (customView == null) return;
            root.removeView(customView);
            customView = null;
            webView.setVisibility(View.VISIBLE);
            if (customCb != null) {
                customCb.onCustomViewHidden();
                customCb = null;
            }
            setImmersiveMode(false);
        }
    }

    private void setImmersiveMode(boolean on) {
        if (Build.VERSION.SDK_INT >= 19) {
            if (on) {
                int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                getWindow().getDecorView().setSystemUiVisibility(flags);
            } else {
                applyEdge();
            }
        }
    }


    private void applyEdge() {
        try {
            if (Build.VERSION.SDK_INT >= 21) {
                if (edgeOn) {
                    getWindow().setStatusBarColor(Color.TRANSPARENT);
                } else {
                    // 恢复默认：清掉强制透明，用主题默认色
                    try {
                        int c = 0xFF000000;
                        try {
                            android.util.TypedValue tv = new android.util.TypedValue();
                            if (getTheme().resolveAttribute(android.R.attr.statusBarColor, tv, true)) {
                                c = tv.data;
                            }
                        } catch (Throwable ignored2) {}
                        getWindow().setStatusBarColor(c);
                    } catch (Throwable ignored) {
                        getWindow().setStatusBarColor(0xFF000000);
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                if (edgeOn) {
                    if (Build.VERSION.SDK_INT >= 30) {
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                    } else {
                        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                    }
                } else {
                    lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT;
                }
                getWindow().setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 19) {
                int flags;
                if (edgeOn) {
                    flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN;
                    if (lightIcons && Build.VERSION.SDK_INT >= 23) {
                        flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                    }
                } else {
                    flags = View.SYSTEM_UI_FLAG_VISIBLE;
                }
                getWindow().getDecorView().setSystemUiVisibility(flags);
            }
            updateWebViewTopMargin();
            pushSatCss();
            logEdge();
        } catch (Throwable ignored) {
        }
    }

    private void updateWebViewTopMargin() {
        try {
            if (webView == null || root == null) return;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) webView.getLayoutParams();
            if (lp == null) {
                lp = new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }
            boolean splashOn = splashShown && !splashRemoved;
            int top = (edgeOn || splashOn) ? 0 : Math.max(0, topInset);
            int bottom = Math.max(0, kbPad);
            if (lp.topMargin == top && lp.bottomMargin == bottom) return;
            lp.topMargin = top;
            lp.bottomMargin = bottom;
            webView.setLayoutParams(lp);
        } catch (Throwable ignored) {
        }
    }

    private int screenHeightSafe() {
        int screenH = getResources().getDisplayMetrics().heightPixels;
        try {
            android.view.Display disp = getWindowManager().getDefaultDisplay();
            android.graphics.Point pt = new android.graphics.Point();
            disp.getRealSize(pt);
            if (pt.y > 0) screenH = pt.y;
        } catch (Throwable ignored) {}
        return screenH;
    }

    /** 与 applyKeyboardInset 共用的压制判断（raw overlap 相对 settledKb） */
    private boolean shouldSuppressKb(int rawOverlap, int screenH) {
        try {
            if (imePassword) return false;
            if (settledKb <= 0) return false;
            if (rawOverlap <= settledKb) return false;
            long now = android.os.SystemClock.uptimeMillis();
            if (hideAt <= 0L || now - hideAt >= 1500L) return false;
            int bumpLimit = (int) (screenH * 0.08f);
            return (rawOverlap - settledKb) <= bumpLimit;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 仅用于读取当前输入框类型，不改变输入行为 */
    private class AppWebView extends WebView {
        AppWebView(android.content.Context c) {
            super(c);
        }

        @Override
        public android.view.inputmethod.InputConnection onCreateInputConnection(
                android.view.inputmethod.EditorInfo outAttrs) {
            android.view.inputmethod.InputConnection ic = super.onCreateInputConnection(outAttrs);
            try {
                int it = outAttrs != null ? outAttrs.inputType : 0;
                int cls = it & android.text.InputType.TYPE_MASK_CLASS;
                int var = it & android.text.InputType.TYPE_MASK_VARIATION;
                boolean pwd = false;
                if (cls == android.text.InputType.TYPE_CLASS_TEXT) {
                    pwd = var == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                            || var == android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                            || var == android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD;
                } else if (cls == android.text.InputType.TYPE_CLASS_NUMBER) {
                    pwd = var == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD;
                }
                if (pwd != imePassword) {
                    imePassword = pwd;
                    try {
                        Logx.INSTANCE.add("[输入框] 密码型=" + (pwd ? "是" : "否")
                                + " inputType=0x" + Integer.toHexString(it));
                    } catch (Throwable ignored) {}
                } else {
                    imePassword = pwd;
                }
            } catch (Throwable ignored) {}
            return ic;
        }
    }




    private int sampleLatest() {
        try {
            if (kbSamples.isEmpty()) return kbPad;
            long[] last = kbSamples.get(kbSamples.size() - 1);
            return (int) last[1];
        } catch (Throwable ignored) {
            return kbPad;
        }
    }

    /** 时间 ≤ t 的最后一个样本的 pad；没有则用起点 */
    private int sampleAt(long t) {
        try {
            if (kbSamples.isEmpty()) return kbPad;
            int val = (int) kbSamples.get(0)[1];
            for (int i = 0; i < kbSamples.size(); i++) {
                long[] s = kbSamples.get(i);
                if (s[0] <= t) val = (int) s[1];
                else break;
            }
            return val;
        } catch (Throwable ignored) {
            return kbPad;
        }
    }

    private void finishKbFollow(String why) {
        try {
            boolean wasAnim = kbAnimating || kbLagTailing;
            if (!wasAnim) return;
            kbAnimating = false;
            kbLagTailing = false;
            try { if (root != null) root.removeCallbacks(kbAnimWatchdog); } catch (Throwable ignored) {}
            try { if (root != null) root.removeCallbacks(kbLagTail); } catch (Throwable ignored) {}
            long now = android.os.SystemClock.uptimeMillis();
            long dur = animStartAt > 0L ? (now - animStartAt) : 0L;
            long lagTail = (animEndAt > 0L) ? (now - animEndAt) : 0L;
            int distinct = animImeValues.size();
            try {
                Logx.INSTANCE.add("[键盘跟随] 帧 结束帧 pad=" + kbPad);
            } catch (Throwable ignored) {}
            try {
                Logx.INSTANCE.add("[键盘跟随] 结束 t=" + now
                        + " 帧数=" + animFrameCount
                        + " 用时=" + dur + "毫秒"
                        + " 不同取值=" + distinct
                        + " 原因=" + why
                        + " 延迟收尾=" + lagTail + "ms");
            } catch (Throwable ignored) {}
            if (distinct <= 1 && dur > 100L && !"延迟收尾".equals(why)) {
                // 仅在真正动画阶段判定；延迟收尾阶段不改 followBroken
                if (animFrameCount > 0) {
                    followBroken = true;
                    try {
                        Logx.INSTANCE.add("[键盘跟随] 不可用 原因=imeNow不随进度变化");
                    } catch (Throwable ignored) {}
                }
            }
            try {
                if (root != null) {
                    root.post(new Runnable() {
                        @Override public void run() {
                            try { applyKeyboardInset(lastIme); } catch (Throwable ignored) {}
                        }
                    });
                } else {
                    applyKeyboardInset(lastIme);
                }
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    /**
     * 键盘高度补偿：只改 WebView 的 bottomMargin。
     * API 30+ 且 imeWorks：min(ime,可见) + 快速反转时压制短暂偏高的 ime。
     */
    private void applyKeyboardInset(int imeBottomFromInsets) {
        try {
            if (root == null) return;
            int[] loc = new int[2];
            root.getLocationOnScreen(loc);
            int rootBottom = loc[1] + root.getHeight();
            int screenH = getResources().getDisplayMetrics().heightPixels;
            try {
                android.view.Display disp = getWindowManager().getDefaultDisplay();
                android.graphics.Point pt = new android.graphics.Point();
                disp.getRealSize(pt);
                if (pt.y > 0) screenH = pt.y;
            } catch (Throwable ignored) {}

            if (lastKbScreenH == 0) lastKbScreenH = screenH;
            if (screenH != lastKbScreenH) {
                if (kbHoldLogActive) {
                    try {
                        long n2 = android.os.SystemClock.uptimeMillis();
                        long held = hideAt > 0L ? (n2 - hideAt) : 0L;
                        Logx.INSTANCE.add("[键盘保持] 结束 t=" + n2 + " 保持了=" + held + "毫秒 原因=屏幕变化");
                    } catch (Throwable ignored) {}
                    kbHoldLogActive = false;
                }
                if (kbAnimating || kbLagTailing) {
                    kbAnimating = false;
                    kbLagTailing = false;
                    try { root.removeCallbacks(kbAnimWatchdog); } catch (Throwable ignored) {}
                    try { root.removeCallbacks(kbLagTail); } catch (Throwable ignored) {}
                }
                settledKb = 0;
                heldKb = 0;
                heldSince = 0L;
                hideAt = 0L;
                lastKbScreenH = screenH;
                try { root.removeCallbacks(kbRecheck); } catch (Throwable ignored) {}
                if (kbPad != 0) {
                    kbPad = 0;
                    updateWebViewTopMargin();
                }
            }

            int ime = imeBottomFromInsets;
            if (Build.VERSION.SDK_INT >= 30 && ime < 0) {
                ime = lastIme;
            }
            int imeKb = Math.max(0, ime);
            android.graphics.Rect visRect = new android.graphics.Rect();
            root.getWindowVisibleDisplayFrame(visRect);
            int visKb = Math.max(0, rootBottom - visRect.bottom);
            int gapBottom = Math.max(0, screenH - rootBottom);
            // ime 从屏幕底量起需减导航栏；vis 已是盖进根视图的高度，不能再减
            int imeOverlap = Math.max(0, imeKb - gapBottom);
            int visOverlap = visKb;
            int thresh = (int) (screenH * 0.15f);
            long now = SystemClock.uptimeMillis();

            int overlap;
            String source;
            if (Build.VERSION.SDK_INT >= 30 && imeWorks) {
                if (imeKb == 0) {
                    overlap = 0;
                    source = "ime";
                } else if (visOverlap >= thresh) {
                    overlap = Math.min(imeOverlap, visOverlap);
                    source = "ime+可见";
                } else {
                    overlap = imeOverlap;
                    source = "ime";
                }
            } else if (Build.VERSION.SDK_INT >= 30 && imeKb > 0) {
                overlap = imeOverlap;
                source = "ime";
            } else {
                overlap = visOverlap;
                if (overlap < thresh) overlap = 0;
                source = "可见区域";
            }

            // 在原始 overlap 变化时结算 settled：上一段 held 持续 ≥500ms 才记入
            int rawKb = overlap;
            long heldMs = 0L;
            if (rawKb != heldKb) {
                if (heldKb > 0 && heldSince > 0L) {
                    heldMs = now - heldSince;
                    if (heldMs >= 500L && !imePassword) {
                        if (settledKb <= 0) settledKb = heldKb;
                        else settledKb = Math.min(settledKb, heldKb);
                    }
                }
                // hideAt 只在「由有键盘变为无」的那一刻设置（所有路径）
                if (rawKb == 0 && heldKb > 0) {
                    hideAt = now;
                }
                // 保持期内键盘又弹出 → 保持结束（仅日志）
                if (rawKb > 0 && kbHoldLogActive) {
                    try {
                        long held = hideAt > 0L ? (now - hideAt) : 0L;
                        Logx.INSTANCE.add("[键盘保持] 结束 t=" + now + " 保持了=" + held + "毫秒 原因=键盘又弹出");
                    } catch (Throwable ignored) {}
                    kbHoldLogActive = false;
                }
                heldKb = rawKb;
                heldSince = now;
                heldMs = 0L;
            } else if (heldSince > 0L) {
                heldMs = now - heldSince;
            }


            // 诊断：原始键盘事件（变化才记，含被压制的）
            try {
                if (imeKb != lastRawImeKb || visKb != lastRawVisKb || gapBottom != lastRawGap) {
                    lastRawImeKb = imeKb;
                    lastRawVisKb = visKb;
                    lastRawGap = gapBottom;
                    String visIme = "-1";
                    try {
                        if (Build.VERSION.SDK_INT >= 30) {
                            android.view.WindowInsets ri = root.getRootWindowInsets();
                            if (ri != null) {
                                visIme = ri.isVisible(android.view.WindowInsets.Type.ime()) ? "是" : "否";
                            }
                        }
                    } catch (Throwable ignored) {}
                    boolean holdingNow = kbPad > 0 && rawKb == 0 && hideAt > 0L
                            && (now - hideAt) < KB_HOLD_MS;
                    Logx.INSTANCE.add("[键盘原始] t=" + now
                            + " imeKb=" + imeKb + " visKb=" + visKb
                            + " 屏幕底距=" + gapBottom
                            + " 可见ime=" + visIme
                            + " 保持中=" + (holdingNow ? "是" : "否"));
                }
            } catch (Throwable ignored) {}

            boolean suppressed = false;
            int useKb = rawKb;
            if (rawKb > 0 && shouldSuppressKb(rawKb, screenH)) {
                suppressed = true;
                long delay = Math.max(0L, hideAt + 1500L - now);
                // 跟随动画中不 postDelayed
                if (!kbAnimating) {
                    try {
                        root.removeCallbacks(kbRecheck);
                        root.postDelayed(kbRecheck, delay);
                    } catch (Throwable ignored) {}
                }
                useKb = settledKb;
            }

            int pad = Math.max(0, useKb);

            // 跟随动画 / 延迟收尾中：不改 kbPad、不悬停、不 postDelayed
            if ((kbAnimating || kbLagTailing) && KB_FOLLOW && imeWorks && !followBroken) {
                return;
            }

            // 收起后约 KB_HOLD_MS 内保持底部边距，避免键盘透明区仍吃触摸
            boolean holding = false;
            long holdLeft = 0L;
            long heldFor = 0L;
            if (rawKb == 0 && kbPad > 0 && hideAt > 0L && now - hideAt < KB_HOLD_MS) {
                holding = true;
                holdLeft = hideAt + KB_HOLD_MS - now;
                pad = kbPad;
                if (!kbHoldLogActive) {
                    kbHoldLogActive = true;
                    try {
                        Logx.INSTANCE.add("[键盘保持] 进入 t=" + now + " kbPad=" + kbPad);
                    } catch (Throwable ignored) {}
                }
                try {
                    root.removeCallbacks(kbRecheck);
                    root.postDelayed(kbRecheck, Math.max(1L, holdLeft));
                } catch (Throwable ignored) {}
            } else if (rawKb == 0 && hideAt > 0L) {
                heldFor = now - hideAt;
                // 保持期已过：允许清零；不要在保持期间 removeCallbacks
                if (kbHoldLogActive && (now - hideAt) >= KB_HOLD_MS) {
                    try {
                        Logx.INSTANCE.add("[键盘保持] 结束 t=" + now + " 保持了=" + heldFor + "毫秒 原因=定时");
                    } catch (Throwable ignored) {}
                    kbHoldLogActive = false;
                }
            }

            if (kbPreWaiting) {
                if (pad <= 0) cancelKbPre(); else kbPrePad = pad;
                return;
            }
            if (pad != kbPad) {
                try {
                    String holdExtra = holding
                            ? (" 保持=是 hold=" + holdLeft)
                            : (rawKb == 0 && heldFor > 0L
                                    ? (" 保持=否 保持了=" + heldFor + "毫秒")
                                    : " 保持=否");
                    Logx.INSTANCE.add("[键盘] ime=" + ime + " 屏幕底距=" + gapBottom
                            + " overlap=" + useKb + " pad=" + pad + " SDK=" + Build.VERSION.SDK_INT
                            + " 来源=" + source + " imeWorks=" + imeWorks
                            + " imeKb=" + imeKb + " visKb=" + visKb
                            + " imeOverlap=" + imeOverlap + " visOverlap=" + visOverlap
                            + " 压制=" + (suppressed ? "是" : "否")
                            + " settled=" + settledKb
                            + " held=" + heldMs + "毫秒"
                            + holdExtra);
                } catch (Throwable ignored) {}
                if (kbPad == 0 && pad > 0 && startKbPre(pad)) {
                    return;
                }
                kbPad = pad;
                updateWebViewTopMargin();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 窗口马上要从 0 缩到 pad：先通知页面，返回 true 表示已进入等待（调用处不要再缩窗口） */
    private boolean startKbPre(int pad) {
        try {
            if (webView == null || root == null || KB_FOLLOW) return false;
            kbPreWaiting = true;
            kbPrePad = pad;
            kbPreAt = android.os.SystemClock.uptimeMillis();
            final long id = ++kbPreId;
            runJs("try{window.__kbPre&&window.__kbPre(" + pad + ")}catch(e){}");
            webView.postVisualStateCallback(id, new android.webkit.WebView.VisualStateCallback() {
                @Override public void onComplete(long requestId) {
                    if (requestId == kbPreId) finishKbPre("页面就绪");
                }
            });
            root.postDelayed(kbPreTimeout, 80L);
            try {
                Logx.INSTANCE.add("[键盘提前] 通知页面 t=" + kbPreAt + " pad=" + pad);
            } catch (Throwable ignored) {}
            return true;
        } catch (Throwable t) {
            kbPreWaiting = false;
            return false;
        }
    }

    private void finishKbPre(String why) {
        try {
            if (!kbPreWaiting) return;
            kbPreWaiting = false;
            kbPreId++;
            try { root.removeCallbacks(kbPreTimeout); } catch (Throwable ignored) {}
            long now = android.os.SystemClock.uptimeMillis();
            try {
                Logx.INSTANCE.add("[键盘提前] 缩小窗口 t=" + now + " 等了=" + (now - kbPreAt)
                        + "毫秒 原因=" + why + " pad=" + kbPrePad);
            } catch (Throwable ignored) {}
            kbPad = kbPrePad;
            updateWebViewTopMargin();
        } catch (Throwable ignored) {}
    }

    private void cancelKbPre() {
        try {
            if (!kbPreWaiting) return;
            kbPreWaiting = false;
            kbPreId++;
            try { root.removeCallbacks(kbPreTimeout); } catch (Throwable ignored) {}
            runJs("try{window.__kbPre&&window.__kbPre(0)}catch(e){}");
            try {
                Logx.INSTANCE.add("[键盘提前] 取消 等待期间键盘收起了");
            } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    private void pushSatCss() {
        try {
            float d = getResources().getDisplayMetrics().density;
            if (d <= 0f) d = 1f;
            float n = edgeOn ? (topInset / d) : 0f;
            String px = String.format(java.util.Locale.US, "%.1f", n);
            runJs("try{document.documentElement.style.setProperty('--sat','" + px + "px')}catch(e){}");
        } catch (Throwable ignored) {
        }
    }

    private void logEdge() {
        try {
            float d = getResources().getDisplayMetrics().density;
            Logx.INSTANCE.add("[边距] 顶部inset=" + topInset + " density=" + d
                    + " 沉浸=" + (edgeOn ? "开" : "关")
                    + " 浅色图标=" + (lightIcons ? "是" : "否"));
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 摄像头和麦克风

    private boolean has(String perm) {
        return ContextCompat.checkSelfPermission(this, perm) == PackageManager.PERMISSION_GRANTED;
    }

    @TargetApi(21)
    private void finishGrant(PermissionRequest request, List<String> res) {
        request.grant(res.toArray(new String[0]));
        if (res.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
            webView.setKeepScreenOn(true); // 视频通话时屏幕常亮，重新加载页面后恢复
        }
    }

    @TargetApi(21)
    private void onMediaPermissionResult() {
        PermissionRequest req = pendingMedia;
        List<String> want = pendingMediaRes;
        pendingMedia = null;
        pendingMediaRes = null;
        if (req == null || want == null) return;

        List<String> ok = new ArrayList<String>();
        for (String r : want) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(r) && has(Manifest.permission.CAMERA)) ok.add(r);
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r) && has(Manifest.permission.RECORD_AUDIO)) ok.add(r);
        }
        if (ok.isEmpty()) {
            req.deny();
            toast("没有授权摄像头或麦克风，请在系统设置里允许");
        } else {
            finishGrant(req, ok);
        }
    }


    /** 通话默认开时，启动页一次性请求麦克风/摄像头；靠 call_perm_asked 只问一次。 */
    private void askCallPermOnce() {
        try {
            if (!DeviceReg.INSTANCE.isCallAllowed(this)) return;
            boolean needAudio = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED;
            boolean needCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                    != PackageManager.PERMISSION_GRANTED;
            if (!needAudio && !needCam) return;
            if (prefs == null) prefs = getSharedPreferences("app_prefs", MODE_PRIVATE);
            if (prefs.getBoolean("call_perm_asked", false)) return;
            prefs.edit().putBoolean("call_perm_asked", true).apply();
            ArrayList<String> need = new ArrayList<String>();
            if (needAudio) need.add(Manifest.permission.RECORD_AUDIO);
            if (needCam) need.add(Manifest.permission.CAMERA);
            ActivityCompat.requestPermissions(this, need.toArray(new String[0]), REQ_CALL_PERM);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < need.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(need.get(i).substring(need.get(i).lastIndexOf('.') + 1));
            }
            Logx.INSTANCE.add("通话权限：启动页首次请求 " + sb.toString());
        } catch (Throwable e) {
            try { Logx.INSTANCE.add("通话权限检查失败 " + e.getClass().getSimpleName()); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MEDIA) {
            if (Build.VERSION.SDK_INT >= 21) onMediaPermissionResult();
        } else if (requestCode == REQ_NOTIF) {
            askCallPermOnce();
        } else if (requestCode == REQ_CALL_PERM) {
            try {
                StringBuilder sb = new StringBuilder("通话权限结果：");
                for (int i = 0; i < permissions.length; i++) {
                    if (i > 0) sb.append("，");
                    String name = permissions[i];
                    int dot = name.lastIndexOf('.');
                    if (dot >= 0) name = name.substring(dot + 1);
                    boolean ok = grantResults != null && i < grantResults.length
                            && grantResults[i] == PackageManager.PERMISSION_GRANTED;
                    sb.append(name).append(ok ? "已授权" : "被拒绝");
                }
                Logx.INSTANCE.add(sb.toString());
            } catch (Throwable ignored) {}
        } else if (requestCode == REQ_STORAGE) {
            final String name = pendingName;
            final byte[] bytes = pendingBytes;
            pendingName = null;
            pendingBytes = null;
            if (name != null && bytes != null) {
                final boolean granted = grantResults.length > 0
                        && grantResults[0] == PackageManager.PERMISSION_GRANTED;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        writeDownload(name, bytes, granted);
                    }
                }).start();
            }
        }
    }

    // ---------------------------------------------------------------- 选择文件

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        try {
            Logx.INSTANCE.add("onActivityResult req=" + requestCode + " code=" + resultCode
                    + " dataNull=" + (data == null));
        } catch (Throwable ignored) {}
        if (shareBridge != null && requestCode == ShareBridge.REQ_PROJECTION) {
            shareBridge.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (nativeLan != null && (requestCode == NativeLan.REQ_LAN_FILES || requestCode == NativeLan.REQ_LAN_SCAN)) {
            nativeLan.onActivityResult(requestCode, resultCode, data);
            return;
        }
        if (requestCode == REQ_FILE && fileCb != null) {
            Uri[] result = null;
            if (Build.VERSION.SDK_INT >= 21) {
                result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            }
            if ((result == null || result.length == 0) && resultCode == Activity.RESULT_OK && data != null) {
                try {
                    android.content.ClipData cd = data.getClipData();
                    Logx.INSTANCE.add("fileChooser raw: data=" + data.getData()
                            + " clip=" + (cd == null ? "null" : String.valueOf(cd.getItemCount()))
                            + " action=" + data.getAction()
                            + " type=" + data.getType()
                            + " flags=" + data.getFlags());
                    android.os.Bundle ex = data.getExtras();
                    Logx.INSTANCE.add("fileChooser raw extras="
                            + (ex == null ? "null" : ex.keySet().toString()));
                    java.util.ArrayList<Uri> found = new java.util.ArrayList<Uri>();
                    if (cd != null) {
                        for (int i = 0; i < cd.getItemCount(); i++) {
                            Uri u = cd.getItemAt(i).getUri();
                            if (u != null) found.add(u);
                        }
                    }
                    if (found.isEmpty() && data.getData() != null) found.add(data.getData());
                    if (found.isEmpty() && ex != null) {
                        for (String k : ex.keySet()) {
                            Object v = ex.get(k);
                            if (v instanceof Uri) {
                                found.add((Uri) v);
                            } else if (v instanceof java.util.List) {
                                for (Object o : (java.util.List<?>) v) {
                                    if (o instanceof Uri) found.add((Uri) o);
                                }
                            } else if (v instanceof Object[]) {
                                for (Object o : (Object[]) v) {
                                    if (o instanceof Uri) found.add((Uri) o);
                                }
                            }
                        }
                    }
                    Logx.INSTANCE.add("fileChooser fallback uris=" + found.size());
                    if (!found.isEmpty()) result = found.toArray(new Uri[0]);
                } catch (Throwable t2) {
                    Logx.INSTANCE.add("fileChooser fallback err=" + t2);
                }
            }
            try {
                Logx.INSTANCE.add("fileChooser result uris="
                        + (result == null ? "null" : String.valueOf(result.length)));
            } catch (Throwable ignored) {}
            fileCb.onReceiveValue(result);
            fileCb = null;
        } else if (requestCode == REQ_FILE) {
            try { Logx.INSTANCE.add("fileChooser result but cb==null"); } catch (Throwable ignored) {}
        }
    }

    // ---------------------------------------------------------------- 下载

    /** 让网页自己把文件取出来（带着登录状态），转成文本交给 HostBridge.save */
    private void fetchAndSave(String url, String contentDisposition, String mimetype) {
        String guess = URLUtil.guessFileName(url, contentDisposition, mimetype);
        String js = "(function(){var u=" + JSONObject.quote(url)
                + ",n=window.__dlName||" + JSONObject.quote(guess) + ";window.__dlName='';"
                + "fetch(u).then(function(r){return r.blob()}).then(function(b){"
                + "var f=new FileReader();"
                + "f.onloadend=function(){HostBridge.save(n,b.type||'',String(f.result))};"
                + "f.onerror=function(){HostBridge.fail(u)};"
                + "f.readAsDataURL(b)}).catch(function(){HostBridge.fail(u)})})()";
        runJs(js);
    }
    /** 页面调用 AppBack.v() 表示支持由 App 转发返回键 */
    class AppBackBridge {
        @JavascriptInterface
        public int v() {
            appBackOn = true;
            return 1;
        }
    }



    /** 当前默认输入法组件 id，失败返回空串 */
    private String currentImeId() {
        try {
            String s = android.provider.Settings.Secure.getString(
                    getContentResolver(),
                    android.provider.Settings.Secure.DEFAULT_INPUT_METHOD);
            return s != null ? s : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 只在主线程页面回调里调用 */
    private void noteCurHost(String url) {
        try {
            curHost = hostOf(url != null ? url : "");
        } catch (Throwable ignored) {
            curHost = "";
        }
    }

    /** 桥方法来源校验：主线程缓存的 curHost 须等于聊天域名 */
    private boolean bridgeChatHostOk() {
        try {
            String h = curHost != null ? curHost : "";
            String chatH = hostOf(chatUrl != null ? chatUrl : "");
            return chatH.length() > 0 && h.equals(chatH);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 结果（含原因、输入法 id）变化时写一行，不写网址和 host */
    private void logImeJudge(String id, boolean yes, String reason) {
        String key = (yes ? "1" : "0") + "|" + reason + "|" + id;
        if (key.equals(lastImeJudgeKey)) return;
        lastImeJudgeKey = key;
        try {
            Logx.INSTANCE.add("[输入法] id=" + id
                    + " 谷歌键盘=" + (yes ? "是" : "否")
                    + " 原因=" + reason);
        } catch (Throwable ignored) {}
    }

    public class HostBridge {
        @JavascriptInterface
        public void save(String name, String mime, String dataUrl) {
            try {
                if (dataUrl == null || dataUrl.length() > MAX_DATA_CHARS) {
                    toast("文件太大，无法保存");
                    return;
                }
                int i = dataUrl.indexOf(',');
                String b64 = i >= 0 ? dataUrl.substring(i + 1) : dataUrl;
                final byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
                final String safe = safeName(name);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        startSave(safe, bytes);
                    }
                });
            } catch (Exception e) {
                toast("保存失败");
            }
        }

        // 视频页发来 connected / ended：记录"是否正在通话"，用于按 Home 键进画中画
        @JavascriptInterface
        public void call(boolean on) {
            inCall = on;
        }

        // 网页的通知转成系统通知；tag 为 vcall 时是来电，用来电铃声
        @JavascriptInterface
        public void notify(final String title, final String body, final String tag) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showSysNotification(title == null ? "" : title,
                            body == null ? "" : body, tag == null ? "" : tag);
                }
            });
        }

        // 网页新消息提醒：带上这批消息的最大序号，已经通知过的不再重复通知
        @JavascriptInterface
        public void notifyMsg(final String title, final String body, final String tag, String seq) {
            long sq = 0;
            try {
                sq = Long.parseLong(seq);
            } catch (Exception ignored) {
            }
            if (sq > 0 && sq <= Notifier.notifiedSeq(ChatActivity.this)) return;
            if (sq > Notifier.lastSeq) Notifier.lastSeq = sq;
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    showSysNotification(title == null ? "" : title,
                            body == null ? "" : body, tag == null ? "" : tag);
                }
            });
        }


        // 带聊天室编号的通用通知；id 与后台 x-ntf 共用去重（ntf_done / ntf_ack）
        @JavascriptInterface
        public void notifyRoom(final String title, final String body, final String id, final int room) {
            final String safeId = id == null ? "" : id.trim();
            if (safeId.length() == 0) return;
            try {
                SharedPreferences st = getSharedPreferences("bg_state", MODE_PRIVATE);
                java.util.ArrayList<String> done = new java.util.ArrayList<String>();
                String rawDone = st.getString("ntf_done", "");
                if (rawDone != null && rawDone.length() > 0) {
                    for (String s : rawDone.split(",")) {
                        s = s.trim();
                        if (s.length() > 0) done.add(s);
                    }
                }
                if (done.contains(safeId)) return;
                done.add(safeId);
                while (done.size() > 30) done.remove(0);
                java.util.ArrayList<String> ack = new java.util.ArrayList<String>();
                String rawAck = st.getString("ntf_ack", "");
                if (rawAck != null && rawAck.length() > 0) {
                    for (String s : rawAck.split(",")) {
                        s = s.trim();
                        if (s.length() > 0) ack.add(s);
                    }
                }
                if (!ack.contains(safeId)) {
                    ack.add(safeId);
                    while (ack.size() > 30) ack.remove(0);
                }
                StringBuilder dsb = new StringBuilder();
                for (int i = 0; i < done.size(); i++) {
                    if (i > 0) dsb.append(',');
                    dsb.append(done.get(i));
                }
                StringBuilder asb = new StringBuilder();
                for (int i = 0; i < ack.size(); i++) {
                    if (i > 0) asb.append(',');
                    asb.append(ack.get(i));
                }
                st.edit().putString("ntf_done", dsb.toString()).putString("ntf_ack", asb.toString()).apply();
            } catch (Throwable ignored) {}
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Notifier.showNtfMsg(ChatActivity.this,
                            title == null ? "" : title,
                            body == null ? "" : body,
                            safeId, room);
                }
            });
        }

        // 把登录信息交给后台查询服务
        @JavascriptInterface
        public void auth(String n, String t, String g, String l) {
            getSharedPreferences("bg_state", MODE_PRIVATE).edit()
                    .putString("name", n).putString("token", t)
                    .putString("grant", g).putString("lgrant", l).apply();
        }

        // 把聊天室名称、是否开通知、昵称交给后台查询服务
        @JavascriptInterface
        public void cfg(String json) {
            getSharedPreferences("bg_state", MODE_PRIVATE).edit().putString("cfg", json).apply();
        }

        // 网页当前同步到的消息序号
        @JavascriptInterface
        public void seq(String v) {
            Notifier.pageSyncAt = System.currentTimeMillis(); // 网页还在同步，说明没被冻住
            long sq = 0;
            try {
                sq = Long.parseLong(v);
            } catch (Exception ignored) {
            }
            SharedPreferences sp = getSharedPreferences("bg_state", MODE_PRIVATE);
            if (sq > sp.getLong("seq", 0)) sp.edit().putLong("seq", sq).apply();
        }

        // 来电界面关了（接听 / 拒绝 / 超时 / 对方取消）：取消来电通知，停掉铃声
        @JavascriptInterface
        public void callEnd() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Notifier.cancelCall(ChatActivity.this);
                }
            });
        }

        // 聊天页要打开的视频网址：记下它的域名，用来放行摄像头 / 麦克风（只认聊天页自己设置的那个）
        @JavascriptInterface
        public void video(String url) {
            try {
                Uri u = Uri.parse(url);
                String sc = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
                String h = hostOf(url);
                // 视频域名可与聊天域名不同：一律加入放行名单
                if ((sc.equals("https") || sc.equals("http")) && h.length() > 0) {
                    videoHost = h;
                    runtimeHosts.add(h);
                }
            } catch (Exception ignored) {
            }
        }

        // 视频页自己的画中画按钮（网页的画中画在 WebView 里不能用）→ 改用软件的画中画
        @JavascriptInterface
        public void pip() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (Build.VERSION.SDK_INT >= 26) {
                        if (!isInPictureInPictureMode()) enterPip();
                    } else {
                        toast("画中画需要安卓 8.0 及以上");
                    }
                }
            });
        }

        @JavascriptInterface
        public void edge(final boolean on) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        edgeOn = on;
                        applyEdge();
                        try {
                            String u = webView != null ? webView.getUrl() : null;
                            String h = hostOf(u != null ? u : "");
                            String chatH = hostOf(chatUrl != null ? chatUrl : "");
                            if (chatH.length() > 0 && h.equals(chatH)) {
                                prefs.edit().putBoolean("edge_last", on).apply();
                            }
                        } catch (Throwable ignored) {}
                    } catch (Throwable ignored) {}
                }
            });
        }

        @JavascriptInterface
        public void statusIcons(final boolean lightBackground) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        lightIcons = lightBackground;
                        applyEdge();
                        try {
                            String u = webView != null ? webView.getUrl() : null;
                            String h = hostOf(u != null ? u : "");
                            String chatH = hostOf(chatUrl != null ? chatUrl : "");
                            if (chatH.length() > 0 && h.equals(chatH)) {
                                prefs.edit().putBoolean("light_last", lightBackground).apply();
                            }
                        } catch (Throwable ignored) {}
                    } catch (Throwable ignored) {}
                }
            });
        }


        @JavascriptInterface
        public void kbHide() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        String u = webView != null ? webView.getUrl() : null;
                        String h = hostOf(u != null ? u : "");
                        String chatH = hostOf(chatUrl != null ? chatUrl : "");
                        if (chatH.length() == 0 || !h.equals(chatH)) {
                            return;
                        }
                        if (!(lastIme > 0 || kbPad > 0)) {
                            return;
                        }
                        try {
                            WindowInsetsControllerCompat ic =
                                    WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
                            if (ic != null) {
                                ic.hide(WindowInsetsCompat.Type.ime());
                            }
                        } catch (Throwable ignored) {}
                        try {
                            Logx.INSTANCE.add("[键盘] 页面请求收起 t=" + android.os.SystemClock.uptimeMillis());
                        } catch (Throwable ignored) {}
                    } catch (Throwable ignored) {}
                }
            });
        }


        @JavascriptInterface
        public boolean imeIsGboard() {
            try {
                String h = curHost != null ? curHost : "";
                String chatH = hostOf(chatUrl != null ? chatUrl : "");
                if (chatH.length() == 0 || !h.equals(chatH)) {
                    logImeJudge("", false, "页面host不符");
                    return false;
                }
                String id = currentImeId();
                boolean yes = id.startsWith("com.google.android.inputmethod.latin/");
                logImeJudge(id, yes, yes ? "谷歌键盘" : "非谷歌输入法");
                return yes;
            } catch (Throwable t) {
                String msg = t.getClass().getSimpleName() + ":" + String.valueOf(t.getMessage());
                String key = "x|" + msg;
                if (!key.equals(lastImeJudgeKey)) {
                    lastImeJudgeKey = key;
                    try {
                        Logx.INSTANCE.add("[输入法] 判断异常 " + msg);
                    } catch (Throwable ignored) {}
                    try {
                        Logx.INSTANCE.add("[输入法] id= 谷歌键盘=否 原因=判断异常");
                    } catch (Throwable ignored) {}
                }
                return false;
            }
        }

        @JavascriptInterface
        public String insetTop() {
            try {
                float d = getResources().getDisplayMetrics().density;
                if (d <= 0f) d = 1f;
                return String.format(java.util.Locale.US, "%.1f", topInset / d);
            } catch (Throwable t) {
                return "0.0";
            }
        }

        /** 存储下载 / 本地播放 API 版本；页面用它判断是否启用新接口 */
        @JavascriptInterface
        public int storageApiVersion() {
            return 1;
        }

        @JavascriptInterface
        public String saveUrl(String key, String url, String fileName, String mime) {
            try {
                if (!bridgeChatHostOk()) return "{\"ok\":false,\"err\":\"origin\"}";
                if (localMedia == null) return "{\"ok\":false,\"err\":\"err\"}";
                final LocalMedia.Emitter em = new LocalMedia.Emitter() {
                    @Override public void emit(final String json) {
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                try {
                                    runJs("window.hostDlEvent&&hostDlEvent(" + JSONObject.quote(json) + ")");
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                };
                return localMedia.saveUrl(key, url, fileName, mime, chatHost, em);
            } catch (Throwable t) {
                return "{\"ok\":false,\"err\":\"err\"}";
            }
        }

        @JavascriptInterface
        public boolean openFile(String key) {
            try {
                if (!bridgeChatHostOk()) return false;
                if (localMedia == null) return false;
                return localMedia.openFile(key);
            } catch (Throwable t) {
                return false;
            }
        }

        @JavascriptInterface
        public String localInfo(String key) {
            try {
                if (!bridgeChatHostOk()) return "{\"have\":false}";
                if (localMedia == null) return "{\"have\":false}";
                return localMedia.localInfo(key);
            } catch (Throwable t) {
                return "{\"have\":false}";
            }
        }

        @JavascriptInterface
        public void fail(final String url) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    openExternal(url);
                }
            });
        }
    }

    private static String safeName(String n) {
        if (n == null) n = "";
        n = n.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        if (n.length() > 120) n = n.substring(n.length() - 120);
        if (n.length() == 0 || n.equals(".") || n.equals("..")) {
            n = "file_" + System.currentTimeMillis();
        }
        return n;
    }

    private void startSave(final String name, final byte[] bytes) {
        if (Build.VERSION.SDK_INT < 23 || Build.VERSION.SDK_INT >= 29 || has(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            new Thread(new Runnable() {
                @Override
                public void run() {
                    writeDownload(name, bytes, true);
                }
            }).start();
        } else {
            pendingName = name;
            pendingBytes = bytes;
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) return f;
        String base = name, ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        for (int i = 1; i < 1000; i++) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) return f;
        }
        return new File(dir, System.currentTimeMillis() + "_" + name);
    }

    /** 优先存到系统"下载"目录；没权限或失败时存到软件自己的目录 */
    private void writeDownload(String name, byte[] bytes, boolean usePublic) {
        if (usePublic && Build.VERSION.SDK_INT >= 29) {
            android.net.Uri uri = null;
            try {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream");
                cv.put(MediaStore.Downloads.IS_PENDING, 1);
                uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (uri != null) {
                    OutputStream os = getContentResolver().openOutputStream(uri);
                    if (os == null) {
                        getContentResolver().delete(uri, null, null);
                    } else {
                        try {
                            os.write(bytes);
                            os.flush();
                        } finally {
                            os.close();
                        }
                        cv.clear();
                        cv.put(MediaStore.Downloads.IS_PENDING, 0);
                        getContentResolver().update(uri, cv, null, null);
                        toast("已保存到下载/" + name);
                        return;
                    }
                }
            } catch (Exception e) {
                if (uri != null) {
                    try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
                }
                // 退回旧路径
            }
        }

        File[] dirs = new File[]{
                usePublic ? Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS) : null,
                getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
        };
        File saved = null;
        boolean inPublic = false;
        for (int k = 0; k < dirs.length && saved == null; k++) {
            File d = dirs[k];
            if (d == null) continue;
            FileOutputStream out = null;
            try {
                d.mkdirs();
                File f = uniqueFile(d, name);
                out = new FileOutputStream(f);
                out.write(bytes);
                out.flush();
                saved = f;
                inPublic = (k == 0);
            } catch (IOException e) {
                // 换下一个目录再试
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException ignored) {
                    }
                }
            }
        }
        if (saved == null) {
            toast("保存失败");
            return;
        }
        MediaScannerConnection.scanFile(this, new String[]{saved.getAbsolutePath()}, null, null);
        toast(inPublic ? "已保存到 下载/" + saved.getName() : "已保存：" + saved.getAbsolutePath());
    }
}
