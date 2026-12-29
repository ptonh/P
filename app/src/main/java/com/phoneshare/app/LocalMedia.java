package com.phoneshare.app;

import android.app.DownloadManager;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.webkit.MimeTypeMap;
import android.webkit.CookieManager;
import android.webkit.WebResourceResponse;

import org.json.JSONObject;

import java.io.FileInputStream;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 页面下载到公共「下载」目录、用其它应用打开、从存储播放（/__local/key + Range）。
 * 不写下载地址、令牌、文件名到日志。
 */
final class LocalMedia {
    private static final String PREFS = "local_media";
    private static final long PROGRESS_MIN_MS = 500L;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<Long, Job> jobs = new ConcurrentHashMap<Long, Job>();

    LocalMedia(Context ctx) {
        this.app = ctx.getApplicationContext();
        try { reconcile(); } catch (Throwable ignored) {}   // 上次进程被杀时没来得及记下的已完成下载，补记
    }

    static final class Job {
        final String key;
        final long id;
        long lastEmit;
        Job(String key, long id) {
            this.key = key;
            this.id = id;
        }
    }

    interface Emitter {
        void emit(String json);
    }

    String saveUrl(String key, String url, String fileName, String mime, String chatHost, Emitter emitter) {
        try {
            if (key == null || key.length() == 0) return fail("bad key");
            if (!safeKey(key)) return fail("bad key");
            if (url == null || url.length() == 0) return fail("bad url");
            Uri u = Uri.parse(url);
            String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
            if (!"https".equals(scheme)) return fail("bad url");
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            String ch = chatHost == null ? "" : chatHost.toLowerCase(Locale.ROOT);
            if (ch.length() == 0 || host.length() == 0 || !host.equals(ch)) return fail("bad url");

            String name = sanitizeName(fileName);
            String mm = (mime == null || mime.length() == 0) ? "application/octet-stream" : mime;
            String sub = appName() + "/" + name;

            DownloadManager.Request req = new DownloadManager.Request(u);
            req.setTitle(name);
            req.setDescription("下载");
            req.setMimeType(mm);
            req.setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            req.setAllowedOverMetered(true);
            req.setAllowedOverRoaming(true);
            try {
                String cookie = CookieManager.getInstance().getCookie(url);
                if (cookie != null && cookie.length() > 0) {
                    req.addRequestHeader("Cookie", cookie);
                }
            } catch (Throwable ignored) {}
            try {
                req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, sub);
            } catch (Throwable t) {
                return fail("storage");
            }

            DownloadManager dm = (DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE);
            if (dm == null) return fail("no dm");
            long id = dm.enqueue(req);
            jobs.put(id, new Job(key, id));
            savePending(id, key, name, mm);
            schedulePoll(dm, id, key, name, mm, emitter);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("id", id);
            return o.toString();
        } catch (Throwable t) {
            return fail("err");
        }
    }

    boolean openFile(String key) {
        try {
            if (!safeKey(key)) return false;
            Rec r = load(key);
            if (r == null) { reconcile(); r = load(key); }
            if (r == null) return false;
            Uri u = resolve(r);
            if (u == null || !exists(r)) {
                remove(key);
                return false;
            }
            if ("file".equals(u.getScheme())) {   // Android 7+ 不能把 file:// 交给别的应用，改走 FileProvider
                u = androidx.core.content.FileProvider.getUriForFile(app,
                        app.getPackageName() + ".fileprovider", new java.io.File(u.getPath()));
            }
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(u, guessMime(r));
            it.setClipData(ClipData.newRawUri("", u));
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            app.startActivity(it);   // 不自己弹选择框：设过默认软件就直接打开，没设过系统会自己问
            return true;
        } catch (android.content.ActivityNotFoundException e) {
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    String localInfo(String key) {
        try {
            if (!safeKey(key)) return "{\"have\":false}";
            Rec r = load(key);
            if (r == null) { reconcile(); r = load(key); }
            if (r == null) return "{\"have\":false}";
            if (!exists(r)) {
                remove(key);
                return "{\"have\":false}";
            }
            JSONObject o = new JSONObject();
            o.put("have", true);
            o.put("size", r.size);
            o.put("name", r.name);
            o.put("mime", r.mime);
            return o.toString();
        } catch (Throwable t) {
            return "{\"have\":false}";
        }
    }

    WebResourceResponse serveLocal(String key, String rangeHeader) {
        try {
            if (!safeKey(key)) return notFound();
            Rec r = load(key);
            if (r == null) { reconcile(); r = load(key); }
            if (r == null) return notFound();
            Uri uri = resolve(r);
            if (uri == null) return notFound();
            long total = querySize(uri);
            if (total <= 0) total = r.size;
            if (total <= 0) { remove(key); return notFound(); }
            long start = 0;
            long end = total - 1;
            boolean hasRange = false;
            if (rangeHeader != null && rangeHeader.trim().startsWith("bytes=")) {
                hasRange = true;   // 带了 Range 就一律答 206（包括 bytes=0-），浏览器才认「支持拖动」
                String spec = rangeHeader.trim().substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma).trim();   // 只回第一段
                int dash = spec.indexOf('-');
                try {
                    if (dash < 0) throw new NumberFormatException();
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.length() == 0) {   // bytes=-N：最后 N 字节
                        long n = Long.parseLong(b);
                        if (n <= 0) return range416(total);
                        start = Math.max(0, total - n);
                        end = total - 1;
                    } else {
                        start = Long.parseLong(a);
                        if (b.length() > 0) end = Math.min(Long.parseLong(b), total - 1);
                    }
                } catch (Exception e) {
                    hasRange = false;   // 读不懂的 Range 当没带
                    start = 0;
                    end = total - 1;
                }
                if (hasRange && (start < 0 || start >= total || start > end)) return range416(total);
            }
            long length = end - start + 1;
            InputStream in = openAt(uri, start);
            if (in == null) { remove(key); return notFound(); }   // 文件已被用户删掉
            InputStream limited = new LimitedInputStream(in, length);
            Map<String, String> headers = new HashMap<String, String>();
            headers.put("Accept-Ranges", "bytes");
            headers.put("Content-Length", String.valueOf(length));
            headers.put("Cache-Control", "no-store");
            if (hasRange) headers.put("Content-Range", "bytes " + start + "-" + end + "/" + total);
            String mime = guessMime(r);
            return new WebResourceResponse(mime, null,
                    hasRange ? 206 : 200,
                    hasRange ? "Partial Content" : "OK",
                    headers, limited);
        } catch (Throwable t) {
            return notFound();
        }
    }

    private WebResourceResponse range416(long total) {
        Map<String, String> h = new HashMap<String, String>();
        h.put("Content-Range", "bytes */" + total);
        h.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", 416, "Range Not Satisfiable",
                h, new java.io.ByteArrayInputStream(new byte[0]));
    }

    private void schedulePoll(final DownloadManager dm, final long id, final String key,
                              final String name, final String mime, final Emitter emitter) {
        main.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    Cursor c = dm.query(new DownloadManager.Query().setFilterById(id));
                    if (c == null) return;
                    try {
                        if (!c.moveToFirst()) return;
                        int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                        long done = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR));
                        long total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                        Job job = jobs.get(id);
                        long now = System.currentTimeMillis();
                        if (st == DownloadManager.STATUS_RUNNING || st == DownloadManager.STATUS_PENDING) {
                            if (job == null || now - job.lastEmit >= PROGRESS_MIN_MS) {
                                if (job != null) job.lastEmit = now;
                                emit(emitter, key, "progress", done, total, null, null);
                            }
                            schedulePoll(dm, id, key, name, mime, emitter);
                        } else if (st == DownloadManager.STATUS_SUCCESSFUL) {
                            jobs.remove(id);
                            String localUri = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
                            long size = total > 0 ? total : done;
                            String finalName = name;
                            try {
                                int ti = c.getColumnIndex(DownloadManager.COLUMN_TITLE);
                                if (ti >= 0) {
                                    String t = c.getString(ti);
                                    if (t != null && t.length() > 0) finalName = t;
                                }
                            } catch (Throwable ignored) {}
                            saveRec(key, localUri == null ? "" : localUri, finalName, size, mime, id);
                            removePending(id);
                            emit(emitter, key, "done", size, size, null, finalName);
                        } else if (st == DownloadManager.STATUS_FAILED) {
                            jobs.remove(id);
                            removePending(id);
                            emit(emitter, key, "fail", done, total, "fail", null);
                        } else {
                            schedulePoll(dm, id, key, name, mime, emitter);
                        }
                    } finally {
                        c.close();
                    }
                } catch (Throwable t) {
                    jobs.remove(id);
                    emit(emitter, key, "fail", 0, 0, "err", null);
                }
            }
        }, PROGRESS_MIN_MS);
    }

    private void emit(Emitter emitter, String key, String status, long done, long total,
                      String err, String name) {
        if (emitter == null) return;
        try {
            JSONObject o = new JSONObject();
            o.put("key", key);
            o.put("status", status);
            o.put("done", done);
            o.put("total", total < 0 ? 0 : total);
            if (err != null) o.put("err", err);
            if (name != null) o.put("name", name);
            emitter.emit(o.toString());
        } catch (Throwable ignored) {}
    }

    private static class Rec {
        String uri;
        String name;
        long size;
        String mime;
        long did;
    }

    private void saveRec(String key, String uri, String name, long size, String mime, long did) {
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit()
                .putString(key + "|u", uri)
                .putString(key + "|n", name == null ? "" : name)
                .putLong(key + "|s", size)
                .putString(key + "|m", mime == null ? "" : mime)
                .putLong(key + "|d", did)
                .apply();
    }

    private Rec load(String key) {
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String uri = p.getString(key + "|u", null);
        long did = p.getLong(key + "|d", 0);
        if ((uri == null || uri.length() == 0) && did <= 0) return null;
        Rec r = new Rec();
        r.uri = uri == null ? "" : uri;
        r.did = did;
        r.name = p.getString(key + "|n", "");
        r.size = p.getLong(key + "|s", 0);
        r.mime = p.getString(key + "|m", "application/octet-stream");
        return r;
    }

    private void remove(String key) {
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        p.edit()
                .remove(key + "|u")
                .remove(key + "|n")
                .remove(key + "|s")
                .remove(key + "|m")
                .remove(key + "|d")
                .apply();
    }

    private boolean exists(Rec r) {
        try {
            Uri u = resolve(r);
            if (u == null) return false;
            InputStream in = openStream(u);
            if (in == null) return false;
            in.close();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private InputStream openStream(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) {
                return new FileInputStream(uri.getPath());
            }
            return app.getContentResolver().openInputStream(uri);
        } catch (Throwable t) {
            return null;
        }
    }

    private long querySize(Uri uri) {
        try {
            if ("file".equals(uri.getScheme())) {
                java.io.File f = new java.io.File(uri.getPath());
                return f.length();
            }
            android.os.ParcelFileDescriptor pfd =
                    app.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd == null) return 0;
            try {
                return pfd.getStatSize();
            } finally {
                pfd.close();
            }
        } catch (Throwable t) {
            return 0;
        }
    }

    /** 优先用系统下载记录里的 content:// 地址（别的应用也能打开）；没有再用记下的 file 地址 */
    private Uri resolve(Rec r) {
        if (r.did > 0) {
            try {
                DownloadManager dm = (DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm != null) {
                    Uri u = dm.getUriForDownloadedFile(r.did);
                    if (u != null) return u;
                }
            } catch (Throwable ignored) {}
        }
        return r.uri.length() > 0 ? Uri.parse(r.uri) : null;
    }

    private String guessMime(Rec r) {
        String m = r.mime == null ? "" : r.mime;
        if (m.length() > 0 && !"application/octet-stream".equals(m)) return m;
        try {
            String n = r.name == null ? "" : r.name;
            int d = n.lastIndexOf('.');
            if (d >= 0) {
                String g = MimeTypeMap.getSingleton().getMimeTypeFromExtension(n.substring(d + 1).toLowerCase(Locale.ROOT));
                if (g != null && g.length() > 0) return g;
            }
        } catch (Throwable ignored) {}
        return m.length() > 0 ? m : "application/octet-stream";
    }

    /** 从 start 字节处开始读：文件描述符直接定位，不用一路 skip */
    private InputStream openAt(Uri uri, long start) {
        try {
            if ("file".equals(uri.getScheme())) {
                FileInputStream f = new FileInputStream(uri.getPath());
                if (start > 0) f.getChannel().position(start);
                return f;
            }
            final android.os.ParcelFileDescriptor pfd = app.getContentResolver().openFileDescriptor(uri, "r");
            if (pfd != null) {
                FileInputStream fis = new FileInputStream(pfd.getFileDescriptor()) {
                    @Override public void close() throws java.io.IOException {
                        try { super.close(); } finally { pfd.close(); }
                    }
                };
                if (start > 0) fis.getChannel().position(start);
                return fis;
            }
        } catch (Throwable ignored) {}
        try {
            InputStream in = app.getContentResolver().openInputStream(uri);
            if (in == null) return null;
            long sk = 0;
            while (sk < start) {
                long n = in.skip(start - sk);
                if (n <= 0) { in.close(); return null; }   // 定位不了就失败，不能悄悄送错位置的内容
                sk += n;
            }
            return in;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 记下「系统下载编号 → 页面标识」；进程中途被杀，之后用 reconcile 补记 */
    private void savePending(long id, String key, String name, String mime) {
        try {
            JSONObject o = new JSONObject();
            o.put("k", key);
            o.put("n", name);
            o.put("m", mime);
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("p|" + id, o.toString()).apply();
        } catch (Throwable ignored) {}
    }

    private void removePending(long id) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("p|" + id).apply();
    }

    /** 把已经下完的「待记」下载补记到本机记录里（进程被杀、App 重启后第一次查询时执行） */
    private void reconcile() {
        SharedPreferences p = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Map<String, ?> all = p.getAll();
        if (all == null || all.isEmpty()) return;
        DownloadManager dm = (DownloadManager) app.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) return;
        for (Map.Entry<String, ?> en : all.entrySet()) {
            String k = en.getKey();
            if (k == null || !k.startsWith("p|")) continue;
            long id;
            try { id = Long.parseLong(k.substring(2)); } catch (Exception e) { p.edit().remove(k).apply(); continue; }
            if (jobs.containsKey(id)) continue;   // 这个进程里正在轮询的，不动
            Cursor c = null;
            try {
                c = dm.query(new DownloadManager.Query().setFilterById(id));
                if (c == null || !c.moveToFirst()) { p.edit().remove(k).apply(); continue; }
                int st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS));
                if (st == DownloadManager.STATUS_SUCCESSFUL) {
                    JSONObject o = new JSONObject(String.valueOf(en.getValue()));
                    String lu = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI));
                    long size = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES));
                    saveRec(o.optString("k"), lu == null ? "" : lu, o.optString("n"), size, o.optString("m"), id);
                    p.edit().remove(k).apply();
                } else if (st == DownloadManager.STATUS_FAILED) {
                    p.edit().remove(k).apply();
                }
            } catch (Throwable ignored) {
            } finally {
                if (c != null) c.close();
            }
        }
    }

    private WebResourceResponse notFound() {
        if (Build.VERSION.SDK_INT >= 21) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                    new HashMap<String, String>(),
                    new java.io.ByteArrayInputStream(new byte[0]));
        }
        return new WebResourceResponse("text/plain", "utf-8",
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    private static boolean safeKey(String key) {
        if (key == null || key.length() == 0 || key.length() > 200) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    private static String sanitizeName(String n) {
        if (n == null) n = "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length() && sb.length() < 120; i++) {
            char c = n.charAt(i);
            if (c < 32 || c == '/' || c == '\\' || c == ':') continue;
            if (c == '.' && sb.length() == 0) continue;
            sb.append(c);
        }
        String s = sb.toString().trim();
        while (s.contains("..")) s = s.replace("..", ".");
        if (s.length() == 0) s = "file";
        return s;
    }

    private String appName() {
        try {
            return app.getString(R.string.app_name);
        } catch (Throwable t) {
            return "phoneshare";
        }
    }

    private static String fail(String err) {
        try {
            return new JSONObject().put("ok", false).put("err", err).toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"err\":\"err\"}";
        }
    }

    /** 只读前 limit 字节的流包装 */
    private static final class LimitedInputStream extends InputStream {
        private final InputStream in;
        private long left;
        LimitedInputStream(InputStream in, long limit) {
            this.in = in;
            this.left = limit;
        }
        @Override public int read() throws java.io.IOException {
            if (left <= 0) return -1;
            int v = in.read();
            if (v >= 0) left--;
            return v;
        }
        @Override public int read(byte[] b, int off, int len) throws java.io.IOException {
            if (left <= 0) return -1;
            if (len > left) len = (int) left;
            int n = in.read(b, off, len);
            if (n > 0) left -= n;
            return n;
        }
        @Override public void close() throws java.io.IOException {
            in.close();
        }
    }
}
