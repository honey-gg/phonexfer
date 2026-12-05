package local.phonexfer.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.util.ArrayList;

/** 一个界面：填地址 / 扫一下，选文件，剩下的交给前台服务。 */
public class MainActivity extends Activity {

    private static final int REQ_PICK = 11;
    private static final int REQ_NOTIF = 12;
    private static final int DISCOVERY_PORT = 8099;

    private static final int BG = 0xFF141414;
    private static final int CARD = 0xFF1C1C1C;
    private static final int TEXT = 0xFFECECEC;
    private static final int DIM = 0xFF9A9A9A;
    private static final int ACCENT = 0xFF5DCAA5;

    private EditText addr;
    private TextView status;
    private TextView detail;
    private TextView logView;
    private ProgressBar bar;
    private Button sendBtn;
    private SharedPreferences prefs;
    private final ArrayList<Uri> pending = new ArrayList<Uri>();
    private boolean fromShare;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("phonexfer", MODE_PRIVATE);
        buildUi();
        addr.setText(prefs.getString("url", ""));
        askNotificationPermission();
        handleIntent(getIntent());
        refreshFromService();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        UploadService.ui = this;
        refreshFromService();
    }

    @Override
    protected void onStop() {
        if (UploadService.ui == this) {
            UploadService.ui = null;
        }
        super.onStop();
    }

    // ------------------------------------------------------------------- UI

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(20), pad, dp(24));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("手机互传");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("锁屏也能继续传 · 断点续传 · 和网页版共用同一个电脑端");
        sub.setTextColor(DIM);
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setPadding(0, dp(4), 0, dp(18));
        root.addView(sub);

        // 地址
        TextView label = new TextView(this);
        label.setText("电脑地址");
        label.setTextColor(DIM);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        root.addView(label);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, 0);
        root.addView(row);

        addr = new EditText(this);
        addr.setHint("http://192.168.43.1:8000");
        addr.setHintTextColor(0xFF6B6B6B);
        addr.setTextColor(TEXT);
        addr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        addr.setSingleLine(true);
        addr.setInputType(InputType.TYPE_TEXT_VARIATION_URI);
        addr.setSelectAllOnFocus(true);   // 点一下全选，改地址不用先删干净
        addr.setBackgroundColor(CARD);
        addr.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(addr, lp);

        Button scan = new Button(this);
        scan.setText("扫描");
        scan.setAllCaps(false);
        LinearLayout.LayoutParams lps = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lps.leftMargin = dp(8);
        row.addView(scan, lps);
        scan.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scanNetwork();
            }
        });

        // 主按钮
        sendBtn = new Button(this);
        sendBtn.setText("选择文件并发送");
        sendBtn.setAllCaps(false);
        sendBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        sendBtn.setTextColor(0xFF06231C);
        sendBtn.setBackgroundColor(ACCENT);
        LinearLayout.LayoutParams lpb = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lpb.topMargin = dp(18);
        root.addView(sendBtn, lpb);
        sendBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (!pending.isEmpty()) {
                    startUpload(pending);
                } else {
                    pickFiles();
                }
            }
        });

        // 进度
        bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100);
        LinearLayout.LayoutParams lpp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(6));
        lpp.topMargin = dp(20);
        root.addView(bar, lpp);
        bar.setVisibility(View.INVISIBLE);

        status = new TextView(this);
        status.setText("空闲");
        status.setTextColor(TEXT);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setPadding(0, dp(10), 0, 0);
        root.addView(status);

        detail = new TextView(this);
        detail.setText("");
        detail.setTextColor(DIM);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        detail.setPadding(0, dp(3), 0, 0);
        root.addView(detail);

        // 小工具
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        tools.setPadding(0, dp(20), 0, 0);
        root.addView(tools);

        Button battery = new Button(this);
        battery.setText("电池优化白名单");
        battery.setAllCaps(false);
        battery.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tools.addView(battery);
        battery.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                askBatteryExemption();
            }
        });

        Button stop = new Button(this);
        stop.setText("停止传输");
        stop.setAllCaps(false);
        stop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        LinearLayout.LayoutParams lpt = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpt.leftMargin = dp(8);
        tools.addView(stop, lpt);
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, UploadService.class);
                i.setAction(UploadService.ACTION_STOP);
                startService(i);
                appendLog("已请求停止");
            }
        });

        // 日志
        logView = new TextView(this);
        logView.setText("");
        logView.setTextColor(0xFF7E7E7E);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setPadding(0, dp(22), 0, 0);
        root.addView(logView);

        setContentView(scroll);
    }

    void refreshFromService() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                status.setText(UploadService.stateText);
                detail.setText(UploadService.detailText);
                int pct = UploadService.percent;
                if (pct > 0) {
                    bar.setVisibility(View.VISIBLE);
                    bar.setProgress(pct);
                } else if (!UploadService.running) {
                    bar.setVisibility(View.INVISIBLE);
                }
                sendBtn.setEnabled(!UploadService.running);
                if (!pending.isEmpty()) {
                    sendBtn.setText("发送已选的 " + pending.size() + " 个文件");
                } else if (!UploadService.running) {
                    sendBtn.setText("选择文件并发送");
                }
            }
        });
    }

    private void appendLog(String msg) {
        String old = logView.getText().toString();
        if (old.length() > 4000) {
            old = old.substring(old.length() - 2000);
        }
        logView.setText(old + msg + "\n");
    }

    // -------------------------------------------------------------- 选文件

    private void pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Exception e) {
            appendLog("打不开文件选择器：" + e);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_NOTIF) {
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null) {
            return;
        }
        ArrayList<Uri> picked = urisFrom(data);
        if (picked.isEmpty()) {
            return;
        }
        for (Uri u : picked) {
            try {
                getContentResolver().takePersistableUriPermission(u,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (Exception ignored) {
                // 有些 provider 不给持久权限，本次进程内照样能读
            }
        }
        startUpload(picked);
    }

    private ArrayList<Uri> urisFrom(Intent data) {
        ArrayList<Uri> out = new ArrayList<Uri>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) {
                    out.add(u);
                }
            }
        }
        // 分享进来的文件走 EXTRA_STREAM，可能是单个 Uri，也可能是一个列表；
        // 个别 App 会硬塞字符串，两种都认。
        Bundle extras = data.getExtras();
        Object extra = extras == null ? null : extras.get(Intent.EXTRA_STREAM);
        if (extra instanceof Uri) {
            addOnce(out, (Uri) extra);
        } else if (extra instanceof String) {
            try {
                addOnce(out, Uri.parse((String) extra));
            } catch (Exception ignored) {
                // 不是合法 uri 就当没收到
            }
        } else if (extra instanceof ArrayList) {
            for (Object o : (ArrayList<?>) extra) {
                if (o instanceof Uri) {
                    addOnce(out, (Uri) o);
                } else if (o instanceof String) {
                    try {
                        addOnce(out, Uri.parse((String) o));
                    } catch (Exception ignored) {
                        // 同上
                    }
                }
            }
        }
        if (out.isEmpty() && data.getData() != null) {
            out.add(data.getData());
        }
        return out;
    }

    private void addOnce(ArrayList<Uri> out, Uri u) {
        if (!out.contains(u)) {
            out.add(u);
        }
    }

    // -------------------------------------------------------------- 发起了

    private void startUpload(ArrayList<Uri> uris) {
        String url = UploadService.trimUrl(addr.getText().toString());
        if (url.length() == 0) {
            pending.clear();
            pending.addAll(uris);
            refreshFromService();
            Toast.makeText(this, "先填电脑地址，或点「扫描」自动找", Toast.LENGTH_LONG).show();
            addr.requestFocus();
            return;
        }
        addr.setText(url);
        prefs.edit().putString("url", url).apply();

        String[] raw = new String[uris.size()];
        for (int i = 0; i < uris.size(); i++) {
            raw[i] = uris.get(i).toString();
        }
        Intent i = new Intent(this, UploadService.class);
        i.setAction(UploadService.ACTION_START);
        i.putExtra(UploadService.EXTRA_URL, url);
        i.putExtra(UploadService.EXTRA_URIS, raw);
        if (Build.VERSION.SDK_INT >= 26) {
            startForegroundService(i);
        } else {
            startService(i);
        }
        pending.clear();
        appendLog("开始发送 " + raw.length + " 个文件 → " + url);
        refreshFromService();
        if (fromShare) {
            // 从别的 App 分享进来时，发起后没必要再停在配置页
            fromShare = false;
            Toast.makeText(this, "已在后台发送，可以锁屏", Toast.LENGTH_SHORT).show();
        }
    }

    // ----------------------------------------------------------- 自动发现

    private void scanNetwork() {
        status.setText("正在找同一网络里的电脑…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final ArrayList<String> found = new ArrayList<String>();
                DatagramSocket sock = null;
                try {
                    sock = new DatagramSocket();
                    sock.setBroadcast(true);
                    sock.setSoTimeout(1200);
                    byte[] req = "PHONEXFER?".getBytes("UTF-8");
                    DatagramPacket out = new DatagramPacket(req, req.length,
                            InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT);
                    sock.send(out);
                    long until = System.currentTimeMillis() + 1500;
                    byte[] buf = new byte[512];
                    while (System.currentTimeMillis() < until) {
                        DatagramPacket in = new DatagramPacket(buf, buf.length);
                        try {
                            sock.receive(in);
                        } catch (SocketTimeoutException te) {
                            break;
                        }
                        String json = new String(in.getData(), 0, in.getLength(), "UTF-8");
                        long port = Proto.jsonLong(json, "port");
                        if (port > 0) {
                            String url = "http://" + in.getAddress().getHostAddress() + ":" + port;
                            if (!found.contains(url)) {
                                found.add(url);
                            }
                        }
                    }
                } catch (Exception e) {
                    // 广播被网络策略拒了，退回手输
                } finally {
                    if (sock != null) {
                        sock.close();
                    }
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (found.isEmpty()) {
                            status.setText("没找到电脑，检查是否连了同一个热点，或手输地址");
                            appendLog("扫描无结果（电脑端是不是没启动？）");
                        } else if (found.size() == 1) {
                            addr.setText(found.get(0));
                            status.setText("已找到电脑：" + found.get(0));
                            appendLog("发现 " + found.get(0));
                        } else {
                            status.setText("找到 " + found.size() + " 台，选一台");
                            final String[] items = found.toArray(new String[0]);
                            new AlertDialog.Builder(MainActivity.this)
                                    .setTitle("选择电脑")
                                    .setItems(items, new android.content.DialogInterface.OnClickListener() {
                                        @Override
                                        public void onClick(android.content.DialogInterface d, int which) {
                                            addr.setText(items[which]);
                                        }
                                    })
                                    .show();
                        }
                    }
                });
            }
        }, "phonexfer-discovery").start();
    }

    // ------------------------------------------------------------- 分享入口

    private void handleIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        android.util.Log.i("phonexfer", "intent action=" + action + " extras="
                + (intent.getExtras() == null ? "null" : intent.getExtras().keySet()));
        if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> uris = urisFrom(intent);
            if (uris.isEmpty()) {
                return;
            }
            fromShare = true;
            String url = UploadService.trimUrl(prefs.getString("url", ""));
            if (url.length() > 0) {
                addr.setText(url);
                startUpload(uris);
            } else {
                pending.clear();
                pending.addAll(uris);
                UploadService.resetState("收到 " + uris.size() + " 个文件，先填电脑地址");
                refreshFromService();
                status.setText("收到 " + uris.size() + " 个文件，先填电脑地址");
            }
        }
    }

    // ------------------------------------------------------------- 权限

    private void askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF);
            }
        }
    }

    private void askBatteryExemption() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                Toast.makeText(this, "已经在白名单里了", Toast.LENGTH_SHORT).show();
                return;
            }
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {
                Toast.makeText(this, "系统没有这个设置页", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
