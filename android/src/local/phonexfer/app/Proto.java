package local.phonexfer.app;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * phonexfer 上传协议的极简实现。
 *
 * 刻意不 import 任何 android.*：这样同一份代码能在桌面 JVM 上对着真实的
 * Python 服务端跑端到端测试，而不是等装到手机上才发现协议对不上。
 *
 * 协议（与网页版完全一致，两边可以互相接着传同一个文件）：
 *   GET  /resume?id&name&size      -> {"offset": 已落盘字节}
 *   POST /upload?id&name&size      -> body = 分片，头 X-Offset 指明起点
 *   POST /complete?id&name&size    -> 落盘改名
 */
public final class Proto {

    /** 一个待发送的文件。 */
    public interface Source {
        String name();

        long size();          // 必须是准确字节数

        long lastModified();  // 仅供生成稳定 id

        InputStream open() throws IOException;
    }

    public interface Listener {
        void progress(long done, long total, double bps);

        void note(String msg);

        boolean cancelled();
    }

    public static final int CHUNK = 8 * 1024 * 1024;
    private static final int BUF = 256 * 1024;
    private static final long WINDOW_MS = 1500;

    private Proto() {
    }

    /** 与网页版 JS 的 idOf() 同算法，跨客户端可以续同一个文件。 */
    public static String idOf(Source s) {
        String key = s.name() + "|" + s.size() + "|" + s.lastModified();
        int h = 0x811C9DC5;    // FNV-1a offset basis
        for (int i = 0; i < key.length(); i++) {
            int x = h ^ key.charAt(i);
            // 网页版是 JS：h * 16777619 先升成 double，超过 2^53 会丢精度，再 >>> 0。
            // 想和浏览器接上同一个断点，就必须照着这个行为算，不能写教科书版 FNV。
            h = (int) (long) ((double) x * 16777619.0);
        }
        return "u" + Long.toString(h & 0xffffffffL, 36) + "_" + Long.toString(s.size(), 36);
    }

    /** 发一个文件，内部自带重连续传。全部失败才抛异常。 */
    public static void transfer(String base, Source s, Listener li) throws IOException {
        String id = idOf(s);
        long size = s.size();
        int fails = 0;
        while (true) {
            try {
                long sent = resumeOffset(base, id, s);
                if (li != null && sent > 0) {
                    li.note("从 " + (sent / 1048576) + " MB 处续传");
                }
                Rate rate = new Rate();
                while (sent < size) {
                    if (cancelled(li)) {
                        throw new Cancelled();
                    }
                    long end = Math.min(sent + CHUNK, size);
                    long got = postChunk(base, id, s, sent, end, rate, li);
                    if (got <= sent || got > size) {
                        throw new Retry("服务端进度异常：" + got);
                    }
                    sent = got;
                    fails = 0;
                }
                complete(base, id, s, size);
                if (li != null) {
                    li.progress(size, size, rate.average());
                }
                return;
            } catch (Cancelled c) {
                throw new IOException("已取消");
            } catch (IOException e) {
                if (!(e instanceof Retry) && !isNetwork(e)) {
                    throw e;
                }
                fails++;
                if (fails > 60) {
                    throw e;
                }
                long wait = Math.min(30, (long) Math.pow(1.5, Math.min(fails, 10)));
                if (li != null) {
                    li.note("连接中断，" + wait + " 秒后自动续传（第 " + fails + " 次）");
                }
                if (!sleep(wait * 1000L, li)) {
                    throw new IOException("已取消");
                }
            }
        }
    }

    // ------------------------------------------------------------------ 单步

    public static long resumeOffset(String base, String id, Source s) throws IOException {
        String body = request("GET", base + "/resume?id=" + enc(id) + "&name=" + enc(s.name())
                + "&size=" + s.size(), null, -1);
        return jsonLong(body, "offset");
    }

    private static long postChunk(String base, String id, Source s,
                                  long start, long end, Rate rate, Listener li) throws IOException {
        long len = end - start;
        HttpURLConnection c = open(base + "/upload?id=" + enc(id) + "&name=" + enc(s.name())
                + "&size=" + s.size());
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(len);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setRequestProperty("X-Offset", Long.toString(start));
        c.setRequestProperty("Connection", "close");

        InputStream in = null;
        OutputStream out = null;
        try {
            out = c.getOutputStream();
            in = s.open();
            skipFully(in, start);
            byte[] buf = new byte[BUF];
            long left = len;
            long done = start;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min((long) buf.length, left));
                if (n < 0) {
                    throw new IOException("文件短于声明长度：" + done + " / " + s.size());
                }
                out.write(buf, 0, n);
                left -= n;
                done += n;
                rate.add(n);
                if (li != null) {
                    li.progress(done, s.size(), rate.rate());
                }
            }
            out.flush();
        } catch (IOException e) {
            c.disconnect();
            throw e;
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }

        int code = c.getResponseCode();
        String body = read(code < 400 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (code == 200) {
            long off = jsonLong(body, "offset");
            return off > 0 ? off : end;
        }
        if (code == 409) {
            // offset 走到服务端前面了（上次被截断），回退重来
            throw new Retry("offset 需要回退：" + body);
        }
        throw new IOException("HTTP " + code + " " + body);
    }

    private static void complete(String base, String id, Source s, long size) throws IOException {
        request("POST", base + "/complete?id=" + enc(id) + "&name=" + enc(s.name())
                + "&size=" + size, new byte[0], 0);
    }

    // ------------------------------------------------------------- HTTP 底座

    private static HttpURLConnection open(String url) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(120000);
        c.setUseCaches(false);
        return c;
    }

    private static String request(String method, String url, byte[] body, long len) throws IOException {
        HttpURLConnection c = open(url);
        c.setRequestMethod(method);
        if (body != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(len);
            OutputStream out = c.getOutputStream();
            try {
                out.write(body);
            } finally {
                closeQuietly(out);
            }
        }
        int code = c.getResponseCode();
        String text = read(code < 400 ? c.getInputStream() : c.getErrorStream());
        c.disconnect();
        if (code != 200) {
            throw new IOException("HTTP " + code + " " + text);
        }
        return text;
    }

    private static String read(InputStream in) throws IOException {
        if (in == null) {
            return "";
        }
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            return new String(bo.toByteArray(), "UTF-8");
        } finally {
            closeQuietly(in);
        }
    }

    // ------------------------------------------------------------------ 工具

    public static long jsonLong(String body, String key) {
        if (body == null) {
            return 0;
        }
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)").matcher(body);
        return m.find() ? Long.parseLong(m.group(1)) : 0;
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8");
        } catch (IOException e) {
            return "";
        }
    }

    /** 按字节跳过；ContentResolver 的流对 skip 支持参差，退化成读掉。 */
    private static void skipFully(InputStream in, long n) throws IOException {
        long left = n;
        byte[] sink = null;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped > 0) {
                left -= skipped;
                continue;
            }
            if (sink == null) {
                sink = new byte[64 * 1024];
            }
            int r = in.read(sink, 0, (int) Math.min((long) sink.length, left));
            if (r < 0) {
                throw new IOException("跳到断点时文件提前结束");
            }
            left -= r;
        }
    }

    private static boolean cancelled(Listener li) {
        return li != null && li.cancelled();
    }

    private static boolean sleep(long ms, Listener li) {
        long until = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < until) {
            if (cancelled(li)) {
                return false;
            }
            try {
                Thread.sleep(Math.min(250, until - System.currentTimeMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private static boolean isNetwork(IOException e) {
        return e instanceof java.net.SocketException
                || e instanceof java.net.SocketTimeoutException
                || e instanceof java.net.UnknownHostException
                || e instanceof java.io.InterruptedIOException
                || e instanceof java.net.ProtocolException
                || e.getMessage() == null
                || e.getMessage().startsWith("HTTP 5");
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // 关闭失败不影响已经写好的字节
            }
        }
    }

    private static final class Retry extends IOException {
        Retry(String msg) {
            super(msg);
        }
    }

    private static final class Cancelled extends IOException {
        Cancelled() {
            super("cancelled");
        }
    }

    /** 滑动窗口速率表：瞬时取最近 1.5 秒，平均取整段会话。 */
    static final class Rate {
        private final long t0 = System.currentTimeMillis();
        private final List<long[]> samples = new ArrayList<long[]>();
        private long done;

        Rate() {
            samples.add(new long[]{t0, 0});
        }

        synchronized void add(long n) {
            long now = System.currentTimeMillis();
            done += n;
            samples.add(new long[]{now, done});
            while (samples.size() > 2 && now - samples.get(1)[0] >= WINDOW_MS) {
                samples.remove(0);
            }
        }

        synchronized double rate() {
            if (samples.size() < 2) {
                return 0;
            }
            long now = System.currentTimeMillis();
            long[] first = samples.get(0);
            long span = now - first[0];
            if (span < 200) {
                return 0;
            }
            return (done - first[1]) * 1000.0 / span;
        }

        synchronized double average() {
            long span = Math.max(1, System.currentTimeMillis() - t0);
            return done * 1000.0 / span;
        }
    }
}
