# phonexfer

手机 ↔ 电脑之间局域网双向传文件。**零依赖**——只用 Python 标准库，电脑端什么都不用装。

日常场景：手机和 Mac 同一 WiFi 下，几十 G 的文件不想折腾 USB 线和第三方 App。

## 下载

Android 发送端 APK：[Releases · v1.0](https://github.com/honey-gg/phonexfer/releases/latest)
（自签名，装的时候允许「未知来源」即可；电脑端见下面的用法）

## 用法

```bash
# 手机 → 电脑（默认存到 ~/Downloads/手机传入）
phonexfer recv

# 指定存放目录
phonexfer recv -d ~/Desktop

# 电脑 → 手机（把当前目录挂成网页，手机浏览器打开即可下载）
phonexfer send

# 只分享指定目录 / 单个文件
phonexfer send ~/Downloads
phonexfer send model.gguf
```

启动后终端会打印 `http://<局域网IP>:8000` 地址，手机浏览器访问即可。Mac 上打开 `…/qr` 可以扫码进入。

## 特性

- **断点续传**：8 MB 分片传输，中断后从已传位置续传，不重传已完成的字节
- **跨重启续传**：分片存在 `<保存目录>/.phonexfer-parts/`，进程被杀掉、热点掉线都不会白传
- **自动重连**：指数退避重试，热点抖动不用手动干预
- **限速选项**：页面提供 30 / 15 / 8 MB/s 三档，手机发热或降频时可用
- **图形界面**：`gui_app.py` 提供可双击的 macOS App，含二维码与实时速度显示
- **Android APK**：`android/` 下是原生发送端，前台服务 + 唤醒锁，**锁屏后继续传**

## 锁屏也能继续传：两条路

手机浏览器有个硬限制：页面一进后台或锁屏，浏览器会把 JS 冻住，上传就停在那里
（不是断线，是脚本被挂起）。所以：

| 方式 | 锁屏后 | 说明 |
| --- | --- | --- |
| 手机浏览器 | 暂停，回页面自动续传 | 页面已申请 Screen Wake Lock，能避免「自动息屏」中断；但手动锁屏拦不住 |
| Android APK | **继续传完** | 前台服务（dataSync）+ PARTIAL_WAKE_LOCK + WifiLock，原生线程不受页面冻结影响 |

APK 与网页用同一套协议（`/resume` `/upload` `/complete`），**两边可以互相接着传同一个文件**
（上传 id 算法刻意对齐了 JS 的行为，见 `Proto.idOf`）。

### 装 APK

```bash
./android/build.sh          # 产出 android/dist/手机互传.apk（约 36 KB，不用 Gradle）
```

把 APK 弄到手机上有三种办法：

1. 电脑上 `phonexfer send android/dist`，手机浏览器打开下载页直接下 APK；
2. `adb install -r android/dist/手机互传.apk`（USB 连着手机）；
3. 微信/QQ 传给自己。

装好后打开 App：点「扫描」自动发现同一热点里的电脑，或直接填地址（`IP:端口` 即可，
默认补 8000），然后选文件发送。也可以从任何文件管理器/相册里「分享 → 手机互传」。

> 小米/OPPO/vivo 这类 ROM 会额外杀后台，第一次用时点一下 App 里的「电池优化白名单」。

## 构建图形界面版

```bash
./build_app.sh                    # 默认输出到 ~/Applications/手机互传.app
./build_app.sh /path/to/xxx.app   # 指定输出路径
```

## 速度是怎么算的

手机端是 8 MB 一片、每片一条独立 HTTP 连接。按「片」计时会得出两种离谱读数：
片内速率（本机回环能到 GB/s 级）和片间空档（建连、`/resume`、`/complete` 都不在分母里）。
所以服务端改成按**传输会话**聚合（`phonexfer.TransferMeter`）：瞬时速率取最近 1.5 秒
滑动窗口，平均速率 = 本次会话搬动的字节 / 会话墙钟时间。

早期版本还有个 bug：完成事件用的是 `os.replace` 改名那几毫秒当「用时」，
20 MB 的文件能显示 5587 MB/s。现在完成速度取会话平均，且超过 2 秒没有进度事件
就把读数清掉，不会停在旧值上。

## 自动发现（UDP 8099）

服务启动后会在 UDP 8099 上应答 `PHONEXFER?` 广播，APK 的「扫描」按钮靠它找出电脑，
省得手抄 IP（热点网段每次重连都可能变）。这个端口被占用不影响传输，只是扫描不可用。

## 实测性能参考

同一热点下实测约 **49.6 MB/s（~400 Mbps）**，17.7 GB 文件。注意 WiFi 的 ping 抖动不能用来推断吞吐瓶颈——可靠依据是协商速率加实际大文件吞吐。

## 说明

绑定的地址是局域网 IP 而非 127.0.0.1，所以本机测试也要用真实 IP 访问。
首次运行时 macOS 可能弹出「允许接入网络」授权，需要点允许。

### 发送模式下不该出现的「空页面 / 权限错误」

macOS 把 `~/Downloads`、`~/Desktop` 这类目录纳入 TCC 保护。启动器是 Python 时，
系统可能不认这个「App」，于是 `os.listdir` 直接被拒（`Operation not permitted`）。

- App 启动前会先探测目标目录可读性，读不到就直接弹窗说明，不会让你把服务起起来才发现。
- 手机端若仍撞上权限问题，页面会给出中文提示页，而不是裸 JSON 500。
- 解决：系统设置 → 隐私与安全性 → 文件与文件夹，给「手机互传」勾上对应目录；或把要分享的
  内容放到不受保护的目录（例如 `~/Documents/共享`）。
