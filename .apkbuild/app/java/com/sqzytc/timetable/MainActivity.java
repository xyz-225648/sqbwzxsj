package com.sqzytc.timetable;

import android.app.Activity;
import android.content.IntentFilter;
import android.content.BroadcastReceiver;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.ClipData;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.Settings;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

public class MainActivity extends Activity {
    /* 一键更新：记住最近一次下载的 id，完成时自动拉起安装界面 */
    /* 下载桥方法在 WebView 的 JavaBridge 线程写、主线程接收器读：
       volatile 保证单值可见，downloadLock 保证 (名字, 下载id) 成对原子快照 */
    private volatile long lastDownloadId = -1L;
    private volatile String lastApkName = null;
    private final Object downloadLock = new Object();
    private BroadcastReceiver dlDone = null;

    // ==================== 自动更新配置 ====================
    // 码云仓库的 raw 地址（结尾带 /），留空表示关闭自动更新。
    // 例：private static final String UPDATE_BASE = "https://gitee.com/zhangsan/sqzy-timetable/raw/master/";
    private static final String UPDATE_BASE = "https://gitee.com/xyz-225648/sqbwzxsj/raw/master/";
    private static final int TIMEOUT_MS = 8000;
    /* 桥 fetchUrl 的单次读取上限：超过 512KB 直接放弃，防止异常大响应撑爆内存 */
    private static final int MAX_FETCH_BYTES = 512 * 1024;
    private static final String UA =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/120.0.0.0 Mobile Safari/537.36";
    private static final String[] MARKERS = {"宿迁职业技术学院作息时间表", "<html"};
    private static final int MIN_HTML = 5000;
    private static final String BASE_URL = "https://gitee.com/";
    /* 页面本体的备用来源（见 pageUrls）：发行版附件 + 码云 contents API */
    private static final String RELEASE_DL = "https://gitee.com/xyz-225648/sqbwzxsj/releases/download/";
    private static final String API_PAGE =
            "https://gitee.com/api/v5/repos/xyz-225648/sqbwzxsj/contents/index.html?ref=master";
    private static final java.util.regex.Pattern API_CONTENT =
            java.util.regex.Pattern.compile("\"content\"\\s*:\\s*\"([^\"]+)\"");
    private static final java.util.regex.Pattern VER_IN_LATEST =
            java.util.regex.Pattern.compile("\"v\"\\s*:\\s*\"(v?[0-9.]+)\"");

    /* 桥参数白名单：下载/分享只放行自家仓库的附件与镜像，其他任何地址都是不可信输入。
       downloadApk 只认 gitee 发行版附件（302 会落到 raw.giteeusercontent.com，一并放行）；
       shareApk 额外放行页面 apkMirrors() 实际用到的三个 jsDelivr 和 ghproxy 前缀。 */
    private static final String OWNER_REPO = "xyz-225648/sqbwzxsj";
    private static final String GITEE_RAW_REL =
            "https://raw.giteeusercontent.com/" + OWNER_REPO + "/releases/download/";

    private static boolean isTrustedApkUrl(String url) {
        return url != null && (url.startsWith(RELEASE_DL) || url.startsWith(GITEE_RAW_REL));
    }

    private static boolean isTrustedShareUrl(String url) {
        if (isTrustedApkUrl(url)) {
            return true;
        }
        return url != null && (url.startsWith("https://raw.githubusercontent.com/" + OWNER_REPO + "/")
                || url.startsWith("https://cdn.jsdelivr.net/gh/" + OWNER_REPO + "@")
                || url.startsWith("https://fastly.jsdelivr.net/gh/" + OWNER_REPO + "@")
                || url.startsWith("https://gcore.jsdelivr.net/gh/" + OWNER_REPO + "@")
                || url.startsWith("https://ghproxy.net/https://raw.githubusercontent.com/" + OWNER_REPO + "/"));
    }

    private WebView web;
    private volatile boolean alive = true;
    /* 前台状态：下载完成回调用它决定是直接拉安装器还是退回发通知 */
    private volatile boolean inForeground = true;
    private volatile boolean sheetOpen = false;
    /* 当前页面是否为壳自己加载的可信内容：桥里敏感的下载/分享/读网络方法以此为准 */
    private volatile boolean pageTrusted = true;
    private static final String CHANNEL_ID = "sqzy_timetable";
    /* 原子自增：原来的 timeMillis()%500 会撞号，两条提醒互相顶掉 */
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_ID =
            new java.util.concurrent.atomic.AtomicInteger(8800);

    /** 暴露给网页：window.SQZY_ANDROID.notify(标题, 内容) */
    public class WebBridge {
        @JavascriptInterface
        public boolean notify(String title, String body) {
            return postNotification(title, body);
        }

        @JavascriptInterface
        public boolean nativeNotifyAvailable() {
            return true;
        }

        @JavascriptInterface
        public String platform() {
            return "android";
        }

        /** 页面读远程文本（版本文件）：HttpURLConnection 不看 MIME、不受 CORS 限制，
            正好绕开 gitee raw 的 text/plain + nosniff（issue IKHWKA #1） */
        @JavascriptInterface
        public String fetchUrl(String url) {
            if (!fromTrustedPage() || url == null || !url.startsWith("https://gitee.com/")) {
                return null;
            }
            try {
                /* 手动跟随重定向：最多 5 跳，每一跳都先校验主机是否落在
                   {gitee.com, raw.giteeusercontent.com} 白名单里 */
                String current = url;
                for (int hop = 0; hop < 5; hop++) {
                    java.net.URL u = new java.net.URL(current);
                    String host = u.getHost();
                    /* 初始入口要求 https，每一跳也必须保持 https，跳转环保持一致 */
                    if (!"https".equals(u.getProtocol()) || host == null
                            || (!host.equals("gitee.com")
                                && !host.equals("raw.giteeusercontent.com"))) {
                        return null;
                    }
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    try {
                        c.setInstanceFollowRedirects(false);
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(8000);
                        c.setRequestProperty("User-Agent", UA);
                        int code = c.getResponseCode();
                        if (code == 200) {
                            return readAllCapped(c.getInputStream(), "UTF-8", MAX_FETCH_BYTES);
                        }
                        if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                            String loc = c.getHeaderField("Location");
                            if (loc == null) {
                                return null;
                            }
                            /* 相对地址按当前 URL 解析 */
                            current = new java.net.URL(u, loc).toString();
                            continue;
                        }
                        return null;
                    } finally {
                        c.disconnect();
                    }
                }
                return null;
            } catch (Exception t) {
                return null;
            }
        }

        /** 一键下载并按「目标版本」命名（原来用当前安装版本命名，通知里看着像下错了版本） */
        @JavascriptInterface
        public String downloadApkAs(String url, String ver) {
            return downloadApk(url, ver);
        }

        /** 页内重载：切换作息后由页面调用，避免 location.reload() 被当成外链丢给系统浏览器 */
        @JavascriptInterface
        public void reloadPage() {
            runOnUiThread(new Runnable() {
                public void run() {
                    try { web.reload(); } catch (Exception ignored) { }
                }
            });
        }

        /** 页面弹层开关状态：设置面板打开时按返回键只关面板，不退出 App */
        @JavascriptInterface
        public void setSheetOpen(boolean open) {
            sheetOpen = open;
        }

        /** 分享安装包（#G）：把本机这份 apk 通过微信 / QQ / 蓝牙发给同学。
            优先用本机已有文件；本机这份不可读/为空时，现下载一份再分享（urls 用 \n 分隔，依次尝试）。
            sha256 可选：给定时，从镜像新下载的内容必须哈希校验通过才会发出去（页面传 program.txt 的 apkSha256）。 */
        @JavascriptInterface
        public String shareApk(final String urls) {
            return shareApk(urls, null);
        }

        @JavascriptInterface
        public String shareApk(final String urls, final String sha256) {
            if (!fromTrustedPage()) return "fail";
            final String wantSha = (sha256 == null ? "" : sha256.trim().toLowerCase());
            try {
                final String base = "sqzy-timetable-" + version();
                final String name = base + ".apk";
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists() && !dir.mkdirs()) return "fail";
                /* 并发重入时两路分享会写同一个 out/out.part：文件名挂 nanoTime 后缀，
                   每次调用各写各的，互不干扰（后缀只留一个 .apk） */
                final File out = new File(dir, base + "-" + System.nanoTime() + ".apk");

                /* 1) 下载目录里那份（可能早先是 0 字节占位文件）—— usable 且与当前包
                   同签名才用：公共目录谁都能写，同名的假包直接跳过走后续下载路径 */
                File dl = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), name);
                if (usable(dl) && sameSignature(dl)) {
                    try { copyFile(dl, out); } catch (Exception ignored) { }
                }
                /* 2) 正在运行的这份 apk */
                if (!usable(out)) {
                    try { copyFile(new File(getPackageCodePath()), out); } catch (Exception ignored) { }
                }
                if (usable(out)) { sendApk(out); return "ok"; }

                /* 3) 本机这份分享不出去（读不到/复制失败）→ 现下一份再分享 */
                final String[] list = (urls == null ? "" : urls).split("\n");
                new Thread(new Runnable() {
                    public void run() {
                        for (String u : list) {
                            u = u.trim();
                            /* 只放行自家仓库的镜像前缀（S9）：任意 http/https 都能下的口子堵死 */
                            if (!isTrustedShareUrl(u)) continue;
                            try {
                                downloadTo(u, out);
                                if (usable(out)) {
                                    if (wantSha.length() == 0 || sha256Of(out).equals(wantSha)) {
                                        sendApk(out);
                                        return;
                                    }
                                    /* 哈希对不上：删掉这份，换下一条镜像重试 */
                                    try { out.delete(); } catch (Exception ignored) { }
                                }
                            } catch (Exception ignored) { }
                        }
                        /* 全部镜像都失败：清掉这次残留的临时文件，别在缓存里攒包 */
                        try { out.delete(); } catch (Exception ignored) { }
                        toastOnUi("安装包下载失败，请先用「一键下载安装包」存一份");
                    }
                }).start();
                return "downloading";
            } catch (Exception t) {
                return "fail";
            }
        }

        /* apk 至少 100KB：半截下载 / 被截断的包不能过这道门槛 */
        private boolean usable(File f) {
            return f != null && f.exists() && f.canRead() && f.length() >= 100 * 1024;
        }

        /* 公共 Download 目录任何应用都能写：同名文件必须与当前安装包同签名才可用，
           否则可能是别人放的假包 —— 直接跳过它，走后续下载路径 */
        private boolean sameSignature(File apk) {
            try {
                PackageManager pm = getPackageManager();
                android.content.pm.PackageInfo self = pm.getPackageInfo(getPackageName(),
                        PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES);
                if (self == null) return false;
                if (Build.VERSION.SDK_INT >= 28) {
                    android.content.pm.PackageInfo apkInfo = pm.getPackageArchiveInfo(
                            apk.getAbsolutePath(), PackageManager.GET_SIGNING_CERTIFICATES);
                    if (apkInfo == null || apkInfo.signingInfo == null
                            || self.signingInfo == null) return false;
                    return java.util.Arrays.equals(apkInfo.signingInfo.getApkContentsSigners(),
                            self.signingInfo.getApkContentsSigners());
                }
                android.content.pm.PackageInfo apkInfo = pm.getPackageArchiveInfo(
                        apk.getAbsolutePath(), PackageManager.GET_SIGNATURES);
                if (apkInfo == null) return false;
                return java.util.Arrays.equals(apkInfo.signatures, self.signatures);
            } catch (Exception t) {
                return false;
            }
        }

        /** 兜底：只有壳自己加载的可信页面才允许用下载/分享/读网络这些桥方法 */
        private boolean fromTrustedPage() {
            return pageTrusted;
        }

        /** 下载到目标文件：先写 .part 再改名，避免分享到半截文件 */
        private void downloadTo(String url, File dst) throws Exception {
            File part = new File(dst.getParentFile(), dst.getName() + ".part");
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(60000);
            c.setInstanceFollowRedirects(true);
            java.io.InputStream in = c.getInputStream();
            java.io.OutputStream os = new java.io.FileOutputStream(part);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } finally {
                try { in.close(); } catch (Exception ignored) { }
                try { os.close(); } catch (Exception ignored) { }
                try { c.disconnect(); } catch (Exception ignored) { }
            }
            if (part.length() < 1024 || !part.renameTo(dst)) {
                try { part.delete(); } catch (Exception ignored) { }
                throw new Exception("download failed");
            }
        }

        private void sendApk(final File f) {
            /* URI 用实际落盘的文件名（shareApk 每次调用文件名都带 nanoTime 后缀） */
            final Uri uri = Uri.parse("content://com.sqzytc.timetable.files/"
                    + Uri.encode(f.getName()));
            final Intent it = new Intent(Intent.ACTION_SEND);
            it.setType("application/vnd.android.package-archive");
            it.putExtra(Intent.EXTRA_STREAM, uri);
            /* EXTRA_STREAM + ClipData 双写、并给 chooser 补授权：
               微信 / QQ 是异步去拉内容的，只带 flag 会读不到（表现就是「空文件」）。 */
            it.setClipData(ClipData.newRawUri("apk", uri));
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            runOnUiThread(new Runnable() {
                public void run() {
                    /* 下载线程可能跑到 Activity 销毁之后：死掉的窗口不拉 chooser */
                    if (!alive || isFinishing()) return;
                    try {
                        Intent chooser = Intent.createChooser(it, "把安装包发给");
                        chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        startActivity(chooser);
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        private void toastOnUi(final String msg) {
            runOnUiThread(new Runnable() {
                public void run() {
                    if (!alive || isFinishing()) return;
                    try { android.widget.Toast.makeText(MainActivity.this, msg, android.widget.Toast.LENGTH_LONG).show(); }
                    catch (Exception ignored) { }
                }
            });
        }

        /* 原子写：先写 .part 再改名（与 downloadTo 同款），中途失败不留半截目标文件 */
        private void copyFile(File src, File dst) throws Exception {
            File part = new File(dst.getParentFile(), dst.getName() + ".part");
            java.io.InputStream in = new java.io.FileInputStream(src);
            java.io.OutputStream os = new java.io.FileOutputStream(part);
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                os.flush();
            } finally {
                try { in.close(); } catch (Exception ignored) { }
                try { os.close(); } catch (Exception ignored) { }
            }
            if (!part.renameTo(dst)) {
                try { part.delete(); } catch (Exception ignored) { }
                throw new Exception("copy failed");
            }
        }

        /** 一键后台下载安装包（#3）：交给系统 DownloadManager，下完点通知安装 */
        @JavascriptInterface
        public String downloadApk(String url) {
            return downloadApk(url, null);
        }

        public String downloadApk(String url, String ver) {
            if (!fromTrustedPage()) return "bad-url";
            /* url 只认自家仓库的发行版附件（S8，302 落地域一并放行） */
            if (!isTrustedApkUrl(url)) return "bad-url";
            /* ver 会拼进文件名/通知/File 路径，只允许 v?数字.数字(.数字)*（S10） */
            if (ver != null && !ver.isEmpty() && !ver.matches("v?\\d+(\\.\\d+)*")) return "bad-url";
            final String tag = (ver == null || ver.isEmpty()) ? version()
                    : (ver.charAt(0) == 'v' ? ver.substring(1) : ver);
            try {
                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                if (dm == null) {
                    return "no-dm";
                }
                String name = "sqzy-timetable-" + tag + ".apk";
                DownloadManager.Request req = new DownloadManager.Request(Uri.parse(url));
                req.setTitle("宿迁职业技术学院作息时间表 " + tag)
                   .setDescription("下载完成后点这条通知即可安装")
                   .setMimeType("application/vnd.android.package-archive")
                   .setNotificationVisibility(
                           DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                   .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name);
                /* (名字, 下载id) 成对写入必须在同一把锁里：enqueue 先落到局部变量，
                   成功后才一起更新；enqueue 抛异常时旧 (名字,id) 对保持完整 */
                synchronized (downloadLock) {
                    long newId = dm.enqueue(req);
                    lastApkName = name;
                    lastDownloadId = newId;
                }
                registerDownloadReceiver();
                return "ok";
            } catch (Exception t) {
                return "fail";
            }
        }

        /** 后台常驻开关（#4）：页面设置里可关 */
        @JavascriptInterface
        public void keepAlive(boolean on) {
            try {
                if (on) {
                    startForegroundService(new Intent(MainActivity.this, KeepAliveService.class));
                } else {
                    stopService(new Intent(MainActivity.this, KeepAliveService.class));
                }
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public boolean ignoringBattery() {
            try {
                android.os.PowerManager pm =
                        (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
                return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
            } catch (Exception t) {
                return false;
            }
        }

        /** 打开系统里本应用的详情页：各厂商的自启动/后台管理入口基本都从这里进 */
        @JavascriptInterface
        public void openAppSettings() {
            try {
                Intent it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(it);
            } catch (Exception ignored) {
            }
        }

        /** 请求加入电池优化白名单（被拒就退回列表页让用户自己选） */
        @JavascriptInterface
        public void requestIgnoreBattery() {
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    Intent it = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName()));
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(it);
                }
            } catch (Exception e) {
                try {
                    Intent it = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(it);
                } catch (Exception ignored) {
                }
            }
        }

        /** 下载完成后自动打开安装界面：把包从「下载」目录复制到缓存，再用 content:// 拉起系统安装器。
         *  为什么绕这一层：Android 7 起不允许用 file:// 安装（FileUriExposedException），必须走 ContentProvider。 */
        private void registerDownloadReceiver() {
            try {
                if (dlDone == null) {
                    dlDone = new BroadcastReceiver() {
                        public void onReceive(Context c, Intent i) {
                            try {
                                if (!DownloadManager.ACTION_DOWNLOAD_COMPLETE.equals(i.getAction())) return;
                                long id = i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L);
                                /* 锁内快照 (名字, 下载id)：回调拿到的一定是同一笔下载的成对值 */
                                final String apkName;
                                synchronized (downloadLock) {
                                    if (id != lastDownloadId) return;
                                    apkName = lastApkName;
                                }
                                DownloadManager dm = (DownloadManager) getSystemService(Context.DOWNLOAD_SERVICE);
                                DownloadManager.Query q = new DownloadManager.Query().setFilterById(id);
                                android.database.Cursor cur = dm.query(q);
                                if (cur == null) return;
                                try {
                                    if (!cur.moveToFirst()) return;
                                    int st = cur.getInt(cur.getColumnIndex(DownloadManager.COLUMN_STATUS));
                                    if (st != DownloadManager.STATUS_SUCCESSFUL) return;
                                } finally {
                                    cur.close();
                                }
                                /* 复制几十 MB 的包不能挡主线程：后台线程备好安装 Intent，
                                   主线程只负责拉起安装器（不在前台或被系统拦下则退回通知） */
                                new Thread(new Runnable() {
                                    public void run() {
                                        final Intent it = prepareInstallIntent(apkName);
                                        if (it == null) return;
                                        runOnUiThread(new Runnable() {
                                            public void run() {
                                                if (!alive || isFinishing()) return;
                                                if (!inForeground) {
                                                    postInstallReadyNotification(it);
                                                    return;
                                                }
                                                try {
                                                    startActivity(it);
                                                } catch (Exception t) {
                                                    postInstallReadyNotification(it);
                                                }
                                            }
                                        });
                                    }
                                }).start();
                            } catch (Exception ignored) { }
                        }
                    };
                }
                IntentFilter f = new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE);
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(dlDone, f, Context.RECEIVER_NOT_EXPORTED);
                else registerReceiver(dlDone, f);
            } catch (Exception ignored) { }
        }

        /** 把下载目录里的 apk 复制到 cacheDir/share，返回能拉起系统安装器的 Intent。
            apkName 是完成回调在锁里快照后传进来的，这里不直接读字段。 */
        private Intent prepareInstallIntent(String apkName) {
            try {
                File dir = new File(getCacheDir(), "share");
                if (!dir.exists() && !dir.mkdirs()) return null;
                File src = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), apkName);
                if (!src.exists()) return null;
                File out = new File(dir, apkName);
                copyFile(src, out);
                Intent it = new Intent(Intent.ACTION_VIEW);
                it.setDataAndType(Uri.parse("content://com.sqzytc.timetable.files/" + apkName),
                        "application/vnd.android.package-archive");
                it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                return it;
            } catch (Exception t) {
                return null;
            }
        }

        /** 拉起安装器失败的回退：用已经备好的 Intent（包已复制到缓存）发通知，不再重复复制 */
        private void postInstallReadyNotification(Intent it) {
            if (it == null) return;
            try {
                ensureChannel();
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm == null) return;
                int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
                if (Build.VERSION.SDK_INT >= 23) {
                    piFlags |= PendingIntent.FLAG_IMMUTABLE;
                }
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 1, it, piFlags);
                Notification.Builder b;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    b = new Notification.Builder(MainActivity.this, CHANNEL_ID);
                } else {
                    b = new Notification.Builder(MainActivity.this);
                }
                b.setContentTitle("新版本已下载完成")
                 .setContentText("点这里继续安装")
                 .setSmallIcon(R.mipmap.ic_launcher)
                 .setContentIntent(pi)
                 .setAutoCancel(true);
                nm.notify(NEXT_ID.getAndIncrement(), b.build());
            } catch (Exception ignored) {
            }
        }

        /** 页面用它比对 program.txt，判断这个安装包本体是不是旧了 */
        @JavascriptInterface
        public String version() {
            try {
                return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception t) {
                return "";
            }
        }
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "上课下课提醒", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("课前/课后的时间提醒");
                nm.createNotificationChannel(ch);
            }
        }
    }

    @SuppressWarnings("deprecation")
    private boolean postNotification(String title, String body) {
        try {
            /* 安卓 13+ 必须先拿到通知权限，否则 notify() 会静默丢弃而我们却报成功 */
            if (Build.VERSION.SDK_INT >= 33
                    && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                       != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1001);
                return false;
            }
            ensureChannel();
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return false;
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
            }
            // 点通知要能回到软件（issue IKHWKA #2）：以前没有 contentIntent，点了没反应
            Intent openApp = new Intent(this, MainActivity.class);
            openApp.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) {
                piFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            b.setContentIntent(PendingIntent.getActivity(this, 0, openApp, piFlags))
             .setContentTitle(title == null ? "作息提醒" : title)
             .setContentText(body == null ? "" : body)
             .setSmallIcon(R.mipmap.ic_launcher)
             .setAutoCancel(true)
             .setDefaults(Notification.DEFAULT_ALL);
            try {
                /* 右侧大图标用校徽：小图标在安卓 5+ 会被系统涂成纯白剪影 */
                b.setLargeIcon(android.graphics.BitmapFactory.decodeResource(
                        getResources(), R.mipmap.ic_launcher));
            } catch (Exception ignored) {
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
                b.setStyle(new Notification.BigTextStyle().bigText(body == null ? "" : body));
            }
            nm.notify(NEXT_ID.getAndIncrement(), b.build());
            return true;
        } catch (Exception t) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setBuiltInZoomControls(false);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        web.setBackgroundColor(Color.parseColor("#f1f5f9"));
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                /* 页面是「HTML 文本 + 基地址」塞进去的，每次热替换都会多一条历史，
                   不清掉的话按返回键会退回到替换前那版界面 */
                v.clearHistory();
                /* 反向判定：shouldOverrideUrlLoading 已拦掉所有页面内导航，壳内出现的
                   http(s) 地址只可能来自自己 loadDataWithBaseURL 的基地址（gitee）；
                   data:/about:blank/file:/null 都是壳自己产生的内容，不算不可信。 */
                boolean untrusted = url != null
                        && (url.startsWith("http://") || url.startsWith("https://"))
                        && !url.startsWith("https://gitee.com/");
                pageTrusted = !untrusted;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView v, String url) {
                /* 本 App 是单页应用，WebView 里不存在合法的页面跳转：任何导航都不得留在壳内。
                   http(s) 交给系统浏览器打开，其余 scheme（javascript:/intent:/file: 等）一律拦掉。
                   否则一旦 WebView 被带到任意第三方页面，那个页面就拿到了完整 SQZY_ANDROID 桥
                   （下载/分享/读网络），这正是 S7 要堵的口子。 */
                if (url != null && (url.startsWith("https://") || url.startsWith("http://"))) {
                    try {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    } catch (Exception ignored) {
                    }
                }
                return true;
            }
        });

        // 本地缓存优先（可能是上次更新拿到的新版本），否则用内置版本 —— 秒开，不等网络。
        // 两条路都必须走 loadDataWithBaseURL：内置版如果用 file:// 打开，
        // 它的 origin 跟更新后的 https origin 不是同一个，localStorage（也就是设置）
        // 会分成两份；而且首次启动几乎马上就会被热替换掉，刚改的设置等于白改。
        String startHtml = pickStartHtml();
        if (isValid(startHtml)) {
            web.loadDataWithBaseURL(BASE_URL, startHtml, "text/html", "utf-8", null);
        } else {
            web.loadUrl("file:///android_asset/index.html");
        }
        web.addJavascriptInterface(new WebBridge(), "SQZY_ANDROID");
        setContentView(web);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                   != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1001);
        }
        ensureChannel();
        // 默认开启后台常驻（#4）；页面设置里可以关
        try {
            startForegroundService(new Intent(this, KeepAliveService.class));
        } catch (Exception ignored) {
        }
        startUpdateCheck();
    }

    private void startUpdateCheck() {
        if (UPDATE_BASE == null || UPDATE_BASE.length() == 0) {
            return;
        }
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try { Thread.sleep(60000); } catch (Exception ignored) { }
                while (alive) {
                    doUpdateCheck();
                    try { Thread.sleep(300000); } catch (Exception ignored) { }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    /** master / main 两个分支都试一下，避免默认分支猜错导致更新失效 */
    private static String[] baseCandidates() {
        String b = UPDATE_BASE.endsWith("/") ? UPDATE_BASE : UPDATE_BASE + "/";
        if (b.contains("/master/")) {
            return new String[]{b, b.replace("/master/", "/main/")};
        }
        if (b.contains("/main/")) {
            return new String[]{b, b.replace("/main/", "/master/")};
        }
        return new String[]{b};
    }

    /** 后台线程：查版本 -> 下载新页面 -> 校验 -> 落盘 -> 回主线程热替换 */
    private void doUpdateCheck() {
        for (String base : baseCandidates()) {
            String html = checkOnce(base);
            if (html != null) {
                final String fresh = html;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (alive && web != null) {
                            web.loadDataWithBaseURL(BASE_URL, fresh, "text/html", "utf-8", null);
                        }
                    }
                });
                return;
            }
        }
    }

    /** 单个地址试一次；没有新版本或出错都返回 null */
    private String checkOnce(String base) {
        try {
            String remoteVer = http(base + "version.txt").trim();
            int nl = remoteVer.indexOf('\n');
            if (nl >= 0) {
                remoteVer = remoteVer.substring(0, nl).trim();
            }
            if (remoteVer.length() == 0) {
                return null;
            }
            String localVer = readText(new File(getFilesDir(), "version.txt"));
            if (localVer != null && remoteVer.equals(localVer.trim())) {
                return null;
            }
            String html = fetchPage(tagOf(remoteVer));
            if (!isValid(html)) {
                return null;
            }
            writeText(new File(getFilesDir(), "index.html"), html);
            writeText(new File(getFilesDir(), "version.txt"), remoteVer);
            return html;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 从 version.txt 的内容里取出版本号（window.SQZY_LATEST={"v": "v2.3.15", ...}） */
    private static String tagOf(String latest) {
        java.util.regex.Matcher m = VER_IN_LATEST.matcher(latest == null ? "" : latest);
        if (!m.find()) {
            return "";
        }
        String v = m.group(1);
        return v.startsWith("v") ? v : "v" + v;
    }

    /**
     * 页面本体的取法，按可靠性排序。
     * 为什么要一串：码云 raw 对**大文件**直接返回
     *   451 The content may contain violation information
     * （2026-09-25 实测：同一个仓库里 ≤24 KB 正常、≥39 KB 全被挡，跟内容无关），
     * 而页面有 148 KB —— 只走 raw 的话「网页热更新」等于断了。
     *   1) 发行版附件：index.html 也挂一份到 release 上，tag 就是版本号
     *   2) contents API：匿名可读、内容永远跟仓库一致（base64）
     *   3) raw：小文件最快；大文件会 451，留着不亏
     */
    private static String[] pageUrls(String tag) {
        java.util.List<String> out = new java.util.ArrayList<String>();
        if (tag != null && tag.length() > 1) {
            out.add(RELEASE_DL + tag + "/index.html");
        }
        out.add(API_PAGE);
        for (String b : baseCandidates()) {
            out.add(b + "index.html");
        }
        return out.toArray(new String[0]);
    }

    /** 取页面：按 pageUrls() 依次试，返回第一个通过校验的；都失败返回 null */
    private static String fetchPage(String tag) {
        for (String u : pageUrls(tag)) {
            try {
                String body = http(u);
                if (u.contains("/contents/")) {
                    java.util.regex.Matcher m = API_CONTENT.matcher(body);
                    if (!m.find()) {
                        continue;
                    }
                    body = new String(android.util.Base64.decode(
                            m.group(1).replace("\\n", "").replace("\n", ""),
                            android.util.Base64.DEFAULT), "UTF-8");
                }
                if (isValid(body)) {
                    Log.i("sqzy", "页面取自 " + u.substring(0, Math.min(60, u.length()))
                            + "（" + body.length() + " 字节）");
                    return body;
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /* 页面版本：从内嵌 HTML 里取 APP_VERSION（v2.5.2 → 20502）；取不到返回 -1 */
    private static final java.util.regex.Pattern PAGE_VER_IN_HTML =
            java.util.regex.Pattern.compile("var APP_VERSION\\s*=\\s*'v?(\\d+)\\.(\\d+)\\.(\\d+)'");

    private static int pageVerNum(String html) {
        if (html == null) {
            return -1;
        }
        java.util.regex.Matcher m = PAGE_VER_IN_HTML.matcher(html);
        if (!m.find()) {
            return -1;
        }
        try {
            return Integer.parseInt(m.group(1)) * 10000
                    + Integer.parseInt(m.group(2)) * 100
                    + Integer.parseInt(m.group(3));
        } catch (Exception t) {
            return -1;
        }
    }

    /* 启动页：缓存页与内置页谁新用谁 —— 装了新 APK 后内置页可能比上次热更的缓存新。
       以前无条件「缓存优先」，新 APK 启动后头几十秒还显示上一版的旧页面（v2.5.2 实测）。 */
    private String pickStartHtml() {
        String cached = readText(new File(getFilesDir(), "index.html"));
        String emb = readAsset("index.html");
        boolean cOk = isValid(cached), eOk = isValid(emb);
        if (cOk && eOk) {
            if (pageVerNum(emb) > pageVerNum(cached)) {
                writeText(new File(getFilesDir(), "index.html"), emb);
                return emb;
            }
            return cached;
        }
        if (cOk) {
            return cached;
        }
        return eOk ? emb : null;
    }

    private static boolean isValid(String html) {
        if (html == null || html.length() < MIN_HTML) {
            return false;
        }
        for (String m : MARKERS) {
            if (html.indexOf(m) < 0) {
                return false;
            }
        }
        return true;
    }

    private static String readAll(InputStream in, String charset) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            bo.write(buf, 0, n);
        }
        return new String(bo.toByteArray(), charset);
    }

    /* 桥 fetchUrl 专用：累计超过 maxBytes 返回 null（比 readAll 多一个封顶） */
    private static String readAllCapped(InputStream in, String charset, int maxBytes) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        int total = 0;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) {
                return null;
            }
            bo.write(buf, 0, n);
        }
        return new String(bo.toByteArray(), charset);
    }

    private static String sha256Of(File f) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            FileInputStream in = new FileInputStream(f);
            try {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            } finally {
                in.close();
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) {
                sb.append(String.format("%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Exception t) {
            return "";
        }
    }

    private static String http(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setInstanceFollowRedirects(true);
            c.setConnectTimeout(TIMEOUT_MS);
            c.setReadTimeout(TIMEOUT_MS);
            c.setRequestProperty("User-Agent", UA);
            c.setRequestProperty("Cache-Control", "no-cache");
            int code = c.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            return readAll(c.getInputStream(), "UTF-8");
        } finally {
            c.disconnect();
        }
    }

    private String readAsset(String name) {
        try {
            return readAll(getAssets().open(name), "UTF-8");
        } catch (Exception t) {
            return null;
        }
    }

    private static String readText(File f) {
        try {
            if (!f.exists()) {
                return null;
            }
            return readAll(new FileInputStream(f), "UTF-8");
        } catch (Exception t) {
            return null;
        }
    }

    /* 原子写：先落 .tmp 再 rename，避免写到一半进程被杀留下半截 index.html/version.txt */
    private static void writeText(File f, String text) {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try {
            FileOutputStream out = new FileOutputStream(tmp);
            try {
                out.write(text.getBytes("UTF-8"));
                out.flush();
            } finally {
                try { out.close(); } catch (Exception ignored) { }
            }
            if (!tmp.renameTo(f)) {
                try { tmp.delete(); } catch (Exception ignored) { }
            }
        } catch (Exception t) {
            try { tmp.delete(); } catch (Exception ignored) { }
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null) {
            if (sheetOpen) {
                /* 设置/弹窗打开时：返回键先关弹窗，不能直接退出到桌面 */
                web.evaluateJavascript(
                        "window.SQZY_BACK_CLOSE_SHEET && window.SQZY_BACK_CLOSE_SHEET()", null);
                return true;
            }
            if (web.canGoBack()) {
                web.goBack();
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onResume() {
        super.onResume();
        inForeground = true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        inForeground = false;
    }

    @Override
    protected void onDestroy() {
        alive = false;
        /* 与 registerDownloadReceiver 配对：漏注销会让接收器一直挂在系统上 */
        try {
            if (dlDone != null) {
                unregisterReceiver(dlDone);
            }
        } catch (Exception ignored) {
        }
        dlDone = null;
        if (web != null) {
            ViewGroup p = (ViewGroup) web.getParent();
            if (p != null) {
                p.removeView(web);
            }
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }
}
