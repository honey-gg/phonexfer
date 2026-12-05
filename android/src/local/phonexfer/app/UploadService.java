package local.phonexfer.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 前台服务 + PARTIAL_WAKE_LOCK：锁屏/息屏后上传线程照常跑。
 *
 * 浏览器版本做不到这件事——手机一锁屏，WebView/Chrome 就把页面脚本挂起，
 * 这不是网络断开，是 JS 被冻结了。只有 native 线程 + 前台服务能绕过去。
 */
public class UploadService extends Service {

    public static final String ACTION_START = "local.phonexfer.app.action.START";
    public static final String ACTION_STOP = "local.phonexfer.app.action.STOP";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_URIS = "uris";

    private static final String CHANNEL = "transfer";
    private static final int NOTIF_ID = 41;

    // 极简的单向 UI 通道：同进程，activity 重建后从这里取最后一条状态
    static volatile MainActivity ui;
    static volatile boolean running;
    static volatile String stateText = "空闲";
    static volatile String detailText = "";
    static volatile int percent = 0;

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private Thread worker;
    private volatile boolean stopFlag;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private long lastNotify;

    public static void resetState(String text) {
        stateText = text;
        detailText = "";
        percent = 0;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "文件传输", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonexfer:upload");
        wakeLock.setReferenceCounted(false);
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
        if (wm != null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "phonexfer:wifi");
            wifiLock.setReferenceCounted(false);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            stopFlag = true;
            cancelled.set(true);
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(intent.getAction())) {
            return START_NOT_STICKY;
        }

        final String base = trimUrl(intent.getStringExtra(EXTRA_URL));
        ArrayList<Uri> uris = new ArrayList<Uri>();
        String[] raw = intent.getStringArrayExtra(EXTRA_URIS);
        if (raw != null) {
            for (String s : raw) {
                if (s != null && s.length() > 0) {
                    uris.add(Uri.parse(s));
                }
            }
        }
        if (uris.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }

        // 必须在 startForegroundService() 之后几秒内进入前台，否则系统直接 ANR 掉
        try {
            startInForeground("准备发送", "0%", 0);
        } catch (Exception e) {
            publish("无法进入前台服务", String.valueOf(e), 0);
            stopSelf();
            return START_NOT_STICKY;
        }

        holdLocks(true);
        running = true;
        stopFlag = false;
        cancelled.set(false);

        final ArrayList<Uri> queue = uris;
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                work(base, queue);
            }
        }, "phonexfer-upload");
        worker.start();
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------------ 干活

    private void work(String base, List<Uri> uris) {
        int total = uris.size();
        int done = 0;
        List<String> failures = new ArrayList<String>();
        try {
            for (Uri uri : uris) {
                if (stopFlag) {
                    break;
                }
                final String label = displayName(uri);
                final int index = done + 1;
                publish("正在发送 " + index + "/" + total + "：" + label, "", 0);
                Proto.Source src = null;
                try {
                    src = sourceOf(uri);
                    Proto.transfer(base, src, new Proto.Listener() {
                        @Override
                        public void progress(long d, long t, double bps) {
                            int pct = t > 0 ? (int) Math.min(100, d * 100 / t) : 0;
                            publish("正在发送 " + index + "/" + total + "：" + label,
                                    human(d) + " / " + human(t) + " · "
                                            + String.format(java.util.Locale.US, "%.1f MB/s", bps / 1048576.0),
                                    pct);
                        }

                        @Override
                        public void note(String msg) {
                            publish("正在发送 " + index + "/" + total + "：" + label, msg,
                                    percent);
                        }

                        @Override
                        public boolean cancelled() {
                            return stopFlag;
                        }
                    });
                    done++;
                } catch (IOException e) {
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    failures.add(label + "：" + msg);
                    publish("失败：" + label, msg, percent);
                } finally {
                    if (src instanceof TempSource) {
                        ((TempSource) src).cleanup();
                    }
                }
            }
        } finally {
            running = false;
            holdLocks(false);
            String text;
            if (stopFlag) {
                text = "已停止（已传的字节都保住了，下次接着传）";
            } else if (failures.isEmpty()) {
                text = "已发送 " + done + " 个文件";
            } else {
                text = "完成 " + done + "/" + total + "，失败 " + failures.size() + " 个";
            }
            publish(text, failures.isEmpty() ? "" : failures.get(failures.size() - 1), 100);
            final Notification n = buildNotification(text,
                    failures.isEmpty() ? "传到电脑" : failures.get(0), 100);
            n.flags |= Notification.FLAG_AUTO_CANCEL;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, n);
            stopForeground(false);
            stopSelf();
        }
    }

    // ------------------------------------------------------------- 文件访问

    private Proto.Source sourceOf(final Uri uri) throws IOException {
        final ContentResolver cr = getContentResolver();
        long size = -1;
        long mtime = 0;
        String name = null;
        Cursor c = null;
        try {
            c = cr.query(uri, null, null, null, null);
            if (c != null && c.moveToFirst()) {
                int ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int si = c.getColumnIndex(OpenableColumns.SIZE);
                if (ni >= 0) {
                    name = c.getString(ni);
                }
                if (si >= 0 && !c.isNull(si)) {
                    size = c.getLong(si);
                }
                int mi = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED);
                if (mi >= 0 && !c.isNull(mi)) {
                    mtime = c.getLong(mi);
                }
            }
        } catch (Exception ignored) {
            // 有些 provider 不支持 query，下面用别的办法
        } finally {
            if (c != null) {
                c.close();
            }
        }

        if (size <= 0) {
            // 某些云盘 / 下载目录不给 SIZE，用 AssetFileDescriptor 的长度兜底
            android.content.res.AssetFileDescriptor afd = null;
            try {
                afd = cr.openAssetFileDescriptor(uri, "r");
                if (afd != null) {
                    size = afd.getLength();
                }
            } catch (Exception ignored) {
                // 还是拿不到就只能报错
            } finally {
                if (afd != null) {
                    try {
                        afd.close();
                    } catch (IOException ignored) {
                        // 忽略
                    }
                }
            }
        }

        if (name == null || name.length() == 0) {
            String p = uri.getLastPathSegment();
            name = p == null ? "unnamed" : p.substring(p.lastIndexOf('/') + 1);
        }

        if (size <= 0) {
            // 云盘/特殊 provider 不报大小，续传协议需要准确长度，
            // 先落到手机缓存算出来再传（本地文件的 provider 都有 SIZE，走不到这里）。
            final String spoolName = name;
            final long spoolMtime = mtime;
            return spoolToCache(uri, spoolName, spoolMtime);
        }

        final long fixedSize = size;
        final String fixedName = name;
        final long fixedMtime = mtime;

        return new Proto.Source() {
            @Override
            public String name() {
                return fixedName;
            }

            @Override
            public long size() {
                return fixedSize;
            }

            @Override
            public long lastModified() {
                return fixedMtime;
            }

            @Override
            public InputStream open() throws IOException {
                InputStream in = getContentResolver().openInputStream(uri);
                if (in == null) {
                    throw new FileNotFoundException("打不开：" + fixedName);
                }
                return new java.io.BufferedInputStream(in, 256 * 1024);
            }
        };
    }

    private Proto.Source spoolToCache(Uri uri, String name, long mtime) throws IOException {
        publish("准备中：这个文件不报大小，先读进手机缓存", name, 0);
        final java.io.File tmp = new java.io.File(getCacheDir(),
                "spool-" + System.currentTimeMillis() + ".bin");
        java.io.InputStream in = getContentResolver().openInputStream(uri);
        if (in == null) {
            throw new FileNotFoundException("打不开：" + name);
        }
        java.io.OutputStream out = new java.io.FileOutputStream(tmp);
        long total = 0;
        long tick = System.currentTimeMillis();
        try {
            byte[] buf = new byte[256 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                total += n;
                long now = System.currentTimeMillis();
                if (now - tick > 400) {
                    tick = now;
                    publish("准备中：正在读取 " + name, human(total), 0);
                }
            }
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 读完了，关不掉也无所谓
            }
            try {
                out.close();
            } catch (IOException ignored) {
                // 同上
            }
        }
        if (total <= 0) {
            tmp.delete();
            throw new IOException("这个文件读出来是空的：" + name);
        }
        return new TempSource(tmp, name, mtime);
    }

    /** 缓存里的临时副本，传完就删。 */
    static final class TempSource implements Proto.Source {
        private final java.io.File file;
        private final String name;
        private final long mtime;

        TempSource(java.io.File file, String name, long mtime) {
            this.file = file;
            this.name = name;
            this.mtime = mtime;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public long size() {
            return file.length();
        }

        @Override
        public long lastModified() {
            return mtime;
        }

        @Override
        public InputStream open() throws IOException {
            return new java.io.BufferedInputStream(new java.io.FileInputStream(file), 256 * 1024);
        }

        void cleanup() {
            file.delete();
        }
    }

    private String displayName(Uri uri) {
        try {
            Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                try {
                    if (c.moveToFirst()) {
                        int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                        if (i >= 0) {
                            String n = c.getString(i);
                            if (n != null && n.length() > 0) {
                                return n;
                            }
                        }
                    }
                } finally {
                    c.close();
                }
            }
        } catch (Exception ignored) {
            // 退回 uri 末段
        }
        String p = uri.getLastPathSegment();
        return p == null ? "文件" : p;
    }

    // ------------------------------------------------------------------ 通知

    private void startInForeground(String title, String text, int pct) {
        Notification n = buildNotification(title, text, pct);
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private Notification buildNotification(String title, String text, int pct) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        b.setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi);
        if (pct > 0) {
            b.setProgress(100, Math.min(100, pct), false);
        } else {
            b.setProgress(100, 0, true);
        }
        return b.build();
    }

    private void publish(String state, String detail, int pct) {
        stateText = state;
        detailText = detail;
        percent = pct;
        MainActivity target = ui;
        if (target != null) {
            target.refreshFromService();
        }
        long now = System.currentTimeMillis();
        if (now - lastNotify > 500) {
            lastNotify = now;
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            try {
                nm.notify(NOTIF_ID, buildNotification(state, detail, pct));
            } catch (Exception ignored) {
                // 通知被系统限流时不影响传输
            }
        }
    }

    // ------------------------------------------------------------------ 锁

    private void holdLocks(boolean on) {
        try {
            if (on) {
                if (wakeLock != null && !wakeLock.isHeld()) {
                    wakeLock.acquire();
                }
                if (wifiLock != null && !wifiLock.isHeld()) {
                    wifiLock.acquire();
                }
            } else {
                if (wakeLock != null && wakeLock.isHeld()) {
                    wakeLock.release();
                }
                if (wifiLock != null && wifiLock.isHeld()) {
                    wifiLock.release();
                }
            }
        } catch (Exception ignored) {
            // 权限异常不该弄挂传输
        }
    }

    @Override
    public void onDestroy() {
        stopFlag = true;
        cancelled.set(true);
        holdLocks(false);
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ----------------------------------------------------------------- 小工具

    static String trimUrl(String raw) {
        String u = raw == null ? "" : raw.trim().replaceAll("\\s+", "");
        if (u.length() == 0) {
            return "";
        }
        // 输入法/粘贴常带脏前缀（"byhttp://..."），从第一个 http 处切
        int h = u.indexOf("http://");
        int s = u.indexOf("https://");
        int cut = (s >= 0 && (h < 0 || s < h)) ? s : h;
        if (cut > 0) {
            u = u.substring(cut);
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        String rest = u.substring(u.indexOf("://") + 3);
        int slash = rest.indexOf('/');
        if (slash >= 0) {
            rest = rest.substring(0, slash);      // 只要 host:port
        }
        int colon = rest.indexOf(':');
        String host = colon >= 0 ? rest.substring(0, colon) : rest;
        String port = colon >= 0 ? rest.substring(colon + 1) : "";
        StringBuilder digits = new StringBuilder();
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                break;      // 端口后面的垃圾直接丢掉
            }
            digits.append(c);
        }
        if (host.length() == 0) {
            host = "127.0.0.1";
        }
        if (digits.length() == 0) {
            digits.append("8000");
        }
        return "http://" + host + ":" + digits;
    }

    static String human(long n) {
        if (n >= 1073741824L) {
            return String.format(java.util.Locale.US, "%.2f GB", n / 1073741824.0);
        }
        if (n >= 1048576L) {
            return String.format(java.util.Locale.US, "%.1f MB", n / 1048576.0);
        }
        if (n >= 1024L) {
            return String.format(java.util.Locale.US, "%.0f KB", n / 1024.0);
        }
        return n + " B";
    }
}
