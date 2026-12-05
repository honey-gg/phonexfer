import local.phonexfer.app.Proto;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * 在桌面 JVM 上直接跑 Proto（不含任何 android 依赖），对着真实的 Python 服务端验证协议。
 * 用法：java ProtoTest <baseUrl> <sourceFile> <saveDir>
 */
public class ProtoTest {

    static final class FileSource implements Proto.Source {
        final File f;
        final String name;
        final long mtime;

        FileSource(File f, String name, long mtime) {
            this.f = f;
            this.name = name;
            this.mtime = mtime;
        }

        public String name() {
            return name;
        }

        public long size() {
            return f.length();
        }

        public long lastModified() {
            return mtime;
        }

        public InputStream open() throws java.io.IOException {
            return new FileInputStream(f);
        }
    }

    static final class Rec implements Proto.Listener {
        final List<String> notes = new ArrayList<String>();
        final List<Double> rates = new ArrayList<Double>();
        long lastPrint;
        boolean cancel;

        public void progress(long done, long total, double bps) {
            long now = System.currentTimeMillis();
            if (now - lastPrint > 300 || done >= total) {
                lastPrint = now;
                System.out.printf("  进度 %5.1f%%  %s  %.1f MB/s%n",
                        total > 0 ? done * 100.0 / total : 0, mb(done) + "/" + mb(total),
                        bps / 1048576.0);
                rates.add(bps);
            }
        }

        public void note(String msg) {
            notes.add(msg);
            System.out.println("  提示：" + msg);
        }

        public boolean cancelled() {
            return cancel;
        }
    }

    static String mb(long n) {
        return String.format("%.1f MB", n / 1048576.0);
    }

    static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        InputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        } finally {
            in.close();
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    static File only(File dir, String name) {
        File exact = new File(dir, name);
        if (exact.isFile()) {
            return exact;
        }
        return null;
    }

    public static void main(String[] args) throws Exception {
        String base = args[0];
        File src = new File(args[1]);
        File save = new File(args[2]);
        String name = src.getName();
        long mtime = 1700000000000L;   // 固定住，保证 uid 可复现

        String mode = args.length > 3 ? args[3] : "fresh";
        FileSource source = new FileSource(src, name, mtime);
        String id = Proto.idOf(source);
        System.out.println("模式=" + mode + "  源=" + name + "  " + mb(src.length()) + "  id=" + id);

        if ("resume".equals(mode)) {
            File partDir = new File(save, ".phonexfer-parts");
            partDir.mkdirs();
            File part = new File(partDir, id + ".part");
            byte[] head = new byte[8 * 1024 * 1024];
            InputStream in = new FileInputStream(src);
            int got = 0;
            while (got < head.length) {
                int n = in.read(head, got, head.length - got);
                if (n < 0) {
                    break;
                }
                got += n;
            }
            in.close();
            Files.write(part.toPath(), java.util.Arrays.copyOf(head, got));
            new File(partDir, id + ".name").delete();
            System.out.println("  预置分片：" + mb(part.length()));
        }

        Rec rec = new Rec();
        long t0 = System.currentTimeMillis();
        Proto.transfer(base, source, rec);
        long cost = Math.max(1, System.currentTimeMillis() - t0);

        File saved = only(save, name);
        if (saved == null) {
            System.out.println("结果：失败，目标文件不存在");
            System.exit(1);
        }
        boolean same = sha256(saved).equals(sha256(src));
        System.out.println("结果：" + (same ? "内容一致" : "内容不一致！")
                + "  用时 " + cost + " ms  服务端文件 " + mb(saved.length()));
        if (rec.rates.size() > 2) {
            double peak = 0;
            for (double r : rec.rates) {
                peak = Math.max(peak, r);
            }
            System.out.printf("  速度读数峰值 %.1f MB/s（应接近真实链路，不应出现几千 MB/s）%n",
                    peak / 1048576.0);
        }
        boolean resumeOk = !"resume".equals(mode) || rec.notes.toString().contains("续传");
        System.out.println("断点续传：" + ("resume".equals(mode) ? (resumeOk ? "已从断点接上" : "没接上") : "不涉及"));
        System.exit(same && resumeOk ? 0 : 1);
    }
}
