# 修狗快传

## Android 版

Android 10 及以上可安装签名 APK。支持粘贴多条 HTTP(S) 文件直链和接收其他应用分享的文本。系统下载管理器负责后台下载、通知和重试，文件保存至 Download/修狗快传。请优先使用 HTTPS，普通 HTTP 传输没有加密。

公开 X 视频会先询问是否同意将作者名与帖子编号发送到第三方 FxTwitter。解析成功后从 video.twimg.com 下载 MP4。私密内容、地区限制、接口变化或网络问题可能导致失败。Android 版未集成桌面版的 aria2、BT、HLS、DASH 或通用视频网页解析。

### 构建 APK

需要 JDK 21、Android SDK Build Tools 35、zip 和 OpenSSL。把 Build Tools 目录加入 PATH，将 ANDROID_JAR 指向已安装平台的 android.jar，然后运行 `./android/build.sh`。输出为 `dist/xiugou-1.0.0.apk` 和 `dist/SHA256SUMS`。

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
