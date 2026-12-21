# 修狗快传

## Android 版

[下载 v1.1.0 签名 APK](https://raw.githubusercontent.com/spinor001/xiugou-kuaichuan/android-v1.1.0/xiugou-1.1.0.apk) · [SHA-256 校验文件](https://raw.githubusercontent.com/spinor001/xiugou-kuaichuan/android-v1.1.0/SHA256SUMS)

支持 Android 10 及以上，可直接覆盖安装 v1.0.0。支持 ARM、ARM64、x86 和 x86_64。

- 粘贴 HTTP(S) 直链、公开 X 帖子、磁力链接或在线 .torrent 地址，每行一个，也可以点击「选择 BT 种子」读取本地种子（上限 8 MiB）。
- 直链和 X 视频可选单连接或 4、8、16 路并行下载，默认 8 路。实际连接数按文件大小调整，每段至少 512 KiB。服务器不支持 Range 或分段响应不符合预期时，回退到单连接。
- BT 通过 libtorrent4j 获取元数据、连接节点和校验文件。下载时会向节点公开 IP 并上传数据，完成后停止做种。速度取决于可用节点，与直连线程设置无关。请只下载有权保存的资源。
- 最多同时处理两个任务，支持后台下载、查看进度、取消和打开文件。下载期间需给临时文件和成品预留空间，建议至少为文件大小的两倍。文件保存至 Download/修狗快传，多文件种子保留子目录。强制停止应用后需重新提交未完成的任务。
- X 视频在确认后将作者名和帖子编号发送至第三方 FxTwitter，再从 video.twimg.com 下载 MP4。私密内容、地区限制和接口变化可能导致失败。请优先使用 HTTPS。HLS、DASH 和通用视频网页解析仍需桌面版。

### 验证记录

在 Android 14 x86_64 模拟器中验证了从 v1.0.0 升级。使用 8 MiB 随机文件及本地测试节点，分别测试 8 路下载、无 Range 回退、磁力链接、在线种子和本地种子，成品的 SHA-256 均与源文件一致。未在 ARM 真机上测试。

### 构建 APK

需要 JDK 21、Android SDK Build Tools 35、curl、zip、unzip 和 OpenSSL。把 Build Tools 目录加入 PATH，将 ANDROID_JAR 指向Android SDK Platform 35 的 android.jar，然后运行 `./android/build.sh`。输出为 `dist/xiugou-1.1.0.apk` 和 `dist/SHA256SUMS`。

构建脚本从 Maven Central 获取 libtorrent4j 2.1.0-39 和对应架构的原生库，并按 android/checksums 校验。第三方许可随 APK 打包在 android/assets 中。

首次构建会在 `~/.config/xiugou-signing` 创建签名密钥和密码文件。请离线备份整个目录，切勿提交。更新同一应用必须沿用原密钥并增加 versionCode。

## Linux 桌面版

在 Linux 桌面运行 `./run.sh`，打开 [本地界面](http://127.0.0.1:17668/)。首次运行会用 Python 3 创建虚拟环境并安装依赖。已在 Ubuntu x86-64、Python 3.14 下验证。

每行粘贴一个地址。最多同时下载 3 个任务，每个任务可选 1、4、8 或 16 路。HTTP 分段和续传依赖服务器支持 Range。暂停会通知下载进程保存进度，重启后未完成的任务需要点击继续。

- 自动识别 HTTP(S)、FTP、磁力链接、在线 .torrent、.meta4、.metalink、.m3u8、.mpd 和 X 帖子。可解码包含受支持地址的常规 thunder:// 链接。BT 下载期间会上传，完成后停止做种。
- X 自动模式选择最高分辨率的音视频合一 HTTPS MP4。若无此格式，可切换到视频网页模式，使用 yt-dlp 的格式选择。其他支持的视频网站也使用该模式。登录受限内容、DRM 和私有加速网络不在支持范围内。
- 默认保存到 ~/Downloads/修狗快传/ 下的独立任务目录。移除记录保留文件。任务原始链接保存在本机 .data/jobs.json 中，含临时凭证的地址请谨慎处理。仅下载可信、获授权的资源。
- 环境变量 DOG_PORT、DOG_DATA 和 DOG_DOWNLOADS 分别调整端口、状态目录和下载目录。服务仅监听本机。关闭浏览器不会停止后台下载。

## 验证

运行 `.venv/bin/python -m unittest -v`。本地测试用 16 MiB 随机文件，每连接每 25 ms 发送 64 KiB，核对文件内容，另测暂停续传、无 Range 回退、链接分类和 HLS 合并解码。

服务运行时用 `.venv/bin/python benchmark.py 'https://x.com/OpenAI/status/2135014448427565210/video/1'` 新建一次实际下载。脚本会额外保存一份文件。

本次样本为 2720 × 1530、60 fps、78.35 秒的 MP4，176,182,948 字节。任务开始到下载进程退出 60.075 秒，含解析 7.167 秒，传输阶段 52.908 秒。传输均速 3.33 MB/s，全程均速 2.93 MB/s，aria2 每秒采样的最高报告值 5.99 MB/s。速度按十进制换算。详见 [逐秒记录](speed.csv)，最后一个采样点在进程退出前，最终大小以落盘文件为准。已用 FFmpeg 完整解码 4,701 帧及 AAC 音轨。没有同条件迅雷对照数据。
