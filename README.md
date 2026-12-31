# 修狗快传

[Android 安装说明](#android-版) · [Linux 桌面版安装说明](#linux-桌面版) · [全部发布版本](https://github.com/spinor001/xiugou-kuaichuan/releases)

## v1.5.0 文件管理、下载恢复与连续播放

[Android APK](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/xiugou-1.5.0.apk) · [Linux amd64 DEB](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/xiugou-kuaichuan-v1.5.0-amd64.deb) · [校验文件与发布说明](https://github.com/spinor001/xiugou-kuaichuan/releases/tag/v1.5.0)

### 管理下载的文件

- **文件管理** 只列出本应用有记录的成品。可按名称或路径搜索，按分类、时间或大小筛选和排序。多文件 BT 任务可以单独查看选中的文件。Android 保留最近 300 条完成记录。旧版本没有记录每个文件地址的任务，仍可从系统下载列表查看。
- **查重与校验** 查重先比大小，再对候选文件计算 SHA-256，不会自动删除。可在文件操作菜单计算并对照 SHA-256。下载单条 HTTP(S) 直链前可填入发布者给出的 64 位校验值，Android 也支持对点播合并成品预先设置校验值。若不一致，任务会停止，成品不会写入目标目录。核对版本和来源后，在任务设置中修改并重试。
- **保存位置** Linux 展开「保存位置、文件名、限速与校验」，用系统选择器指定保存位置。每个任务仍有独立子目录。Android 点「保存目录」授权一个可写文件夹，也可恢复默认目录。目录设置只影响新任务，暂停的 Android 任务可单独更换目录。
- **重命名和移除** Linux 的「管理」可定位、重命名或移至系统回收站。Android 支持分享和保留后缀重命名。系统不支持回收时，永久删除需再次确认。仅移除记录会保留已保存的文件。
- **安装包** 下载 APK 变成 `.bin` 或没有后缀时，请看 [APK 后缀修复](#apk-后缀修复)。应用不会自动安装文件。

### 断网、限速和过期链接

- 两端都可按任务限速，单位为 KiB/s，填 0 取消。新建任务时发现相同来源会提示确认。HTTP(S) 直链可暂停后替换失效链接。只有来源和最终跳转仍指向同一资源、长度及强 ETag 一致、已有数据通过校验，才会跨链接复用断点。仅签名和有效期等临时参数允许变动。
- Linux 的直链遇到暂时性网络故障会在分块重试后释放下载名额，按 5、10、20、40、60 秒间隔尝试恢复，可在设置中关闭。临时服务器错误最多追加三轮，并尊重服务器指定的等待时间。授权错误及无效 APK 需先检查链接。直链及边下边播 BT 支持运行中改限速，其他引擎请暂停再继续。
- Android 的「下载设置」可设置仅 Wi-Fi、任务累计流量上限和限速。单次文件名与预期校验值仅用于下一条直链或点播。网络不符合条件时，后台服务保存断点并等待网络恢复。服务被系统终止后，请重新打开应用并点「继续」。通知权限可选，允许后可在通知中暂停、继续或管理任务。
- Android 流量按下载数据估算，计入重试，未计入上传和协议开销。BT 采样可能略超上限。达到预算时任务暂停，请提高上限或设为 0 后继续。实际流量以系统及运营商统计为准。

### 播放和拖动进度

- **连续播放** 两端都支持上一集、下一集、自动连播和记忆播放进度。Android 在播放器「设置」中切换，桌面在控制面板中切换。倍速、音轨和字幕等设置可保留。Android 外挂字幕需按需重新选择。清除播放记录不删除视频。
- **BT 优先选集** 选中需要的多集视频后，点「优先选集」切换优先文件。播放中拖动会先请求目标附近的分块。绿色表示已校验，Linux 的蓝色表示一个显示区间中只有部分分块就绪。Android 还显示预计连续缓冲量，可在播放设置中调整 1 至 16 MiB 的预取窗口。变码率视频的时间映射是估算，实际读取会重新核验对应分片。

- **Linux 桌面** 点击「播放本地文件」、已完成任务的「播放」或下载中的「边下边播」。应用启动并管理一个本机 mpv 窗口。可以在网页上暂停、拖动、调速、全屏、选音轨、调音量和音画延迟、加载本地字幕、选双字幕、调整字幕时间与字号，以及调节亮度、对比度和饱和度。
- **本机 mpv 配置** 优先使用 `~/.local/bin/mpv`，否则使用 PATH 中的 mpv。保留本机的配置、脚本、滤镜和快捷键。新增脚本后重新打开视频即可加载。识别、翻译等扩展取决于本机安装的脚本与模型，需要本地文件的扩展请等下载完成再用。安装包不含个人配置。网页只发送限定的控制指令，文件和字幕由系统选择器选取。
- **Android** 点击「播放本地文件」或已完成任务，应用内直接播放。多文件任务可以选集，单个成品长按可用外部应用打开。支持倍速、横竖屏、内嵌和外挂字幕、第二字幕、音轨选择、音量、音频延迟、人声/低音/夜间音效、画面比例与色彩调节。第二字幕支持 SRT、WebVTT，最大 4 MiB，可独立调字号和延迟。建议使用 UTF-8。移动端内置 LibVLC，不加载 Linux 上的 mpv 脚本。
- **BT 任务** Linux 添加任务前保留「BT 边下边播」勾选，Android 获取文件列表后直接点「边下边播」。选好文件后，拖动进度条会让引擎优先请求目标位置及相邻分块，播放器只读取校验通过的数据。完成时可继续播放，关闭播放器不影响下载。暂停或取消任务会中止在线播放。桌面边下边播支持 BT v1 和混合种子。老任务可在下载完成后直接播放。
- 部分格式需要先取得文件尾部的索引。拖动速度取决于节点是否拥有目标分块、连接质量、播放器缓存和关键帧间隔。无可用节点时无法保证播放或下载，损坏的文件和设备不支持的编码也可能无法播放。

### Android 点播下载

粘贴以 `.m3u8` 或 `.mpd` 结尾的媒体清单地址（可带查询参数）。支持未加密的 HLS 点播和单 Period 静态 DASH，自动选择可用的视频和音频轨。完成后将 MP4 写入所选目录，默认保存在 `Download/修狗快传`。

- 支持 HLS 主清单、分离音轨、字节范围、TS 中的 H.264/AAC、分片 MP4，以及 DASH SegmentTemplate、SegmentTimeline、SegmentList 和 SegmentBase。完整 MP4 经检查后原样保存。分片封装不重新编码，受系统解封装和编码支持限制。
- 点播分片并行度最多 16，按清单顺序封装。失败的分片单独重试，暂停后保留可校验的缓存。清单变更时重新下载，合并和复制成品需预留额外空间。直播、多 Period、加密和 DRM 内容不支持。

### HTTP(S) 直链与可分段的 X 媒体

- 默认智能调速，每个文件可选上限 1、4、8、16、32、64 或 128 路。先探测 Range 支持，初始最多 8 路，按分块数、实际吞吐和错误动态增减。小文件用较少连接。限流时可手动降低上限。界面显示速度趋势、活动连接、重试次数及可估算的剩余时间。
- 分块请求中断或遇到临时错误时，最多退避重试 5 次。支持暂停，重开应用后点「继续」。跨进程恢复会核对原地址、长度、强 ETag 或 Last-Modified，并按 CRC32 检查已写入的分块数据，损坏部分会重新请求。CRC32 用于本地断点检查，不验证发布者身份。
- 不支持 Range 时回退单连接。缺少可靠版本标记或资源发生变化时会重新下载。网络长期不可用时保留可用断点，可暂停自动重连或手动重试。任务记录及临时文件可能包含原始地址，请勿分享。
- BT 由节点交换和分片校验控制。桌面版 FTP、Metalink、旧版 aria2 断点与播放列表仍使用原引擎，单源连接或并行片段上限 16。128 是直链并发上限，不能保证提速倍数。

### 选择 BT 文件

桌面版勾选「BT 下载前先选文件」，然后添加磁链、在线种子或选择本地 .torrent。Android 在确认框勾选「多文件种子先选文件，再下载」。任务显示「选择文件」时勾选需要的项目。种子文件上限 8 MiB。暂停和重启可复用缓存的元数据，并由 BT 引擎校验已有分片。不同文件共享 BT 分片时，下载所选文件可能需要相邻文件的少量数据。

在 Linux 中，暂停或失败后可进入设置清理断点。清理 BT 缓存会把该任务的整个未完成目录移入回收站，其中包括已下完的单集，操作前请检查。Android「取消并删除」清理该任务的临时数据。

## 纯磁力链接

粘贴只有 `magnet:?xt=urn:btih:…` 的链接即可开始。桌面版会探测多个 DHT 入口并保留路由表，Android 版会在 DHT 首次连通时按需重新查找节点。获取元数据阶段会显示等待时间和连接情况，180 秒仍未拿到元数据会停止并提示原因。这个时间限制不适用于后续文件传输。

- DHT 入口无响应时，检查当前网络是否允许 UDP，或换用发布者提供的带 Tracker 磁链或原始种子。DHT 有响应也需要其他在线节点提供元数据和文件。
- 公开资源可自选补充 HTTPS Tracker，默认关闭。桌面版一次粘贴一条，Android 在确认下载时勾选，适用于本批次中符合条件的磁链。已有 Tracker、指定节点或含其他来源参数的链接，以及种子文件均不会补充。
- 勾选会向 tracker.nekomi.cn、t1.hloli.org 和 tracker.aburaya.live 发送资源哈希和 IP 地址。私有资源请勿勾选。桌面版重试同一任务会沿用该任务的选择。BT 下载期间也会向其他节点公开 IP 并上传数据。

## 公开 X 媒体 · v1.2.0

在自动模式粘贴 X 或 Twitter 帖子地址。整帖会按顺序下载全部媒体，带 `/photo/N` 或 `/video/N` 的链接只下载第 N 项。序号从 1 开始，混合帖子按附件实际顺序计数。链接中的 photo 不一定是静态图片。解析会将作者和帖子编号发送至第三方 FxTwitter，私密内容、已删除的帖子、地区限制或缺少可用媒体源时可能失败。公开 CDN 直链不需要第三方解析。

- 静态图片优先原图，支持常见 JPG、PNG、WebP、GIF 和 AVIF。视频优先高码率 MP4。单帖多项按序号分别保存。
- X 常用无声 MP4 封装动图。默认保留 MP4，并尝试另存循环 GIF。只需原文件时取消勾选。GIF 副本为节省内存会缩放和采样，Android 长边最多 320 像素、最多 180 帧，Linux 长边最多 480 像素、每秒 12 帧。过长或无法转换时仍保留 MP4。
- Linux 和 Android 支持仅提供公开 HLS 点播的视频。Linux 在 FxTwitter 解析失败时尝试 yt-dlp 视频路径。以上不包含受保护的媒体、直播录制或任意外链网页。

## Android 版

[下载修狗快传 v1.5.0 APK](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/xiugou-1.5.0.apk) · [SHA-256 校验文件](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/xiugou-1.5.0.apk.sha256)

支持 Android 10 及以上，包含 ARM、ARM64、x86 和 x86_64。v1.5.0（versionCode 8）使用原包名 `io.github.spinor001.xiugou` 和原签名，可覆盖升级 v1.4.0、v1.4.1 等使用同一签名的旧版。已安装的「修狗快传·媒体」使用独立包名，可以共存，任务记录各自保留。安装后打开「修狗快传」。

- 粘贴 HTTP(S) 直链、公开 X 帖子、磁力链接或在线 .torrent 地址，每行一个，也可以点击「选择 BT 种子」读取本地种子（上限 8 MiB）。
- 直链采用 512 KiB 基础分块，大文件自动增大分块。下载前检查临时文件及保存成品所需的可用空间。
- BT 通过 libtorrent4j 获取元数据、连接节点和校验文件。下载时会向节点公开 IP 并上传数据，完成后停止做种。速度取决于可用节点，与直连线程设置无关。请只下载有权保存的资源。
- 最多同时处理两个任务，支持后台下载、查看进度、取消和打开文件。下载期间需给临时文件和成品预留空间，建议至少为文件大小的两倍。文件默认保存至 `Download/修狗快传`，多文件种子保留子目录。强制停止后重新打开应用，点击「继续」恢复。取消并删除会清理该任务的临时文件，已经保存的成品会保留。
- X 帖子在确认后从 pbs.twimg.com 或 video.twimg.com 下载对应图片或 MP4。私密内容、地区限制和接口变化可能导致失败。请优先使用 HTTPS。其他通用视频网页解析需桌面版。

### APK 后缀修复

- 直链下载会读取服务器的附件名和最终跳转地址。对标为 APK、保存为 `.bin` 或缺少后缀的文件，应用会用 Android 解析安装包，再决定是否补上 `.apk`。遇到重名时，任务列表显示系统实际保存的名称。
- 旧文件可在 Android 的「最近任务」点「检查 APK 后缀」，或者进入「文件管理」搜索名称，点「更多」→「检查 APK 后缀」。核对原文件名、目标文件名和包名后点「确认改名」。检查在本地完成，取消不改文件。部分设备检查时需要为临时副本保留空间。
- 点击已完成的 APK 任务可查看安装包目录，默认是 `Download/修狗快传`。修狗快传不会自动安装应用。识别出包名只能说明文件格式可解析，请另行核对来源和发布者提供的校验值。
- Linux 在「文件管理」→「管理」检查 APK 格式。通过后会建议新文件名，需单独确认改名。两端均不会将普通 ZIP 或拆分安装包强行改为单个 APK。

### 验证记录

v1.5.0 在 Android 14 x86_64 模拟器上覆盖安装，复现并修复旧版的 `.bin` 和无后缀文件，确认重名文件分别保留，内容校验值不变。16 个下载样本中 10 个真实 APK 和 4 个其他文件按预期保存，登录页和无效 APK 被拒绝。已验证自选目录、重命名、查重、Wi-Fi 切换、流量上限暂停、换链续传、私有 BT 选集、拖动和连播。9 个 HLS/DASH 样本经 APK 内的封装器处理后，解码音视频与原始素材一致。未在 ARM 真机和实际移动网络上测试。

v1.4.0 在 Android 14 x86_64 模拟器上验证了覆盖升级、BT 下载中拖动与下载结束后的继续播放、HEVC 双音轨 MKV、内嵌字幕、主副外挂字幕、延迟、画面调节、横竖屏和 FLAC 播放。对 9 条合成点播清单用 APK 的合并器生成 MP4，逐个用 FFmpeg 解码并对照原始音视频流哈希。没有测试 ARM 实机、扬声器或耳机实际听感。

v1.3.0 在 Android 14 x86_64 模拟器上测试了覆盖升级、96 MiB 直链暂停后强制停止应用并继续、256 MiB 自适应并发、磁链元数据缓存与多文件选择。已核对落盘文件 SHA-256。未在 ARM 真机验证。

v1.2.1 在 Android 14 x86_64 模拟器上验证了覆盖安装、磁链确认框默认不补充 Tracker、元数据等待状态。经本地节点用带节点信息的磁链和在线种子各下载一个 8 MiB 随机文件，两个文件的 SHA-256 均与源文件相同。未在 ARM 真机验证。

v1.2.0 在 Android 14 x86_64 模拟器使用真实的 /photo/1 动图链接测试。原始 MP4 校验一致，系统无法读取片长时通过 JCodec 解码生成 5 秒、60 帧的循环 GIF。混排索引、静态格式、变体选择与无效链接通过离线测试，未在 ARM 真机验证。构建后运行 `android/test.sh`，需 ANDROID_JAR 和 JDK。

旧版 v1.1.0 在 Android 14 x86_64 模拟器中验证了从 v1.0.0 升级。使用 8 MiB 随机文件及本地测试节点，分别测试 8 路下载、无 Range 回退、磁力链接、在线种子和本地种子，成品的 SHA-256 均与源文件一致。未在 ARM 真机上测试。

### 构建 APK

需要 JDK 21、Android SDK Build Tools 35、curl、zip、unzip 和 OpenSSL。把 Build Tools 目录加入 PATH，将 ANDROID_JAR 指向 Android SDK Platform 35 的 android.jar，运行 `./android/build.sh --media` 生成共存版 APK 和校验文件。若要构建覆盖升级版，必须使用与原 APK 相同的签名，运行 `./android/build.sh`。

构建脚本从 Maven Central 获取 JCodec 0.2.5、libtorrent4j 2.1.0-39、LibVLC for Android 3.7.8 和对应架构的原生库，并核对 SHA-256。第三方许可随 APK 打包在 [android/assets](android/assets) 中。LibVLC 的源码、编译和替换说明见 [libvlc.txt](android/assets/libvlc.txt)。使用兼容的自编译 AAR 时，替换 `.deps/lt/libvlc-all-3.7.8.aar` 并更新 [android/libvlc.sh](android/libvlc.sh) 中的摘要，再用自己的密钥构建签名。

构建后运行 `./android/test.sh` 检查下载、磁链、播放分块、字幕与点播逻辑。可选的 Linux 原生 libtorrent4j 测试需要对应版本的 `.deps/lt/lib/x86_64/libtorrent4j.so`。安装 FFmpeg 后运行 `./android/test-streams.sh` 生成测试清单并解码。连接 Android SDK 模拟器后，设置 ANDROID_SERIAL 并运行以下命令，可额外检查 APK 内的封装代码和系统媒体组件。脚本只使用本地合成素材和模拟器临时目录。

```bash
XG_MUX_APK=dist/xiugou-1.5.0.apk ./android/test-streams.sh
```

共存版在 `~/.config/xiugou-media-signing` 初始化密钥。覆盖升级版使用 `~/.config/xiugou-signing` 中已有的签名密钥和密码文件。请离线备份整个目录，切勿提交。更新同一应用必须沿用原密钥并增加 versionCode。

## Linux 桌面版

### Ubuntu 安装（amd64）

[下载 v1.5.0 DEB 安装包](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/xiugou-kuaichuan-v1.5.0-amd64.deb) · [下载 Linux SHA-256 校验文件](https://github.com/spinor001/xiugou-kuaichuan/releases/download/v1.5.0/SHA256SUMS-linux)

已在 Ubuntu 22.04 x86-64 桌面验证。包内附带独立的 Python 3.12、aria2、yt-dlp 和 libtorrent，APT 会按需安装 FFmpeg、mpv、Zenity 等系统依赖。将两个文件保存到同一目录，在该目录打开终端，运行以下命令。校验通过后才会安装。

```bash
sha256sum -c SHA256SUMS-linux && sudo apt install ./xiugou-kuaichuan-v1.5.0-amd64.deb
```

从旧版 DEB 升级时，请先暂停正在下载的任务。升级后若用户服务仍在运行，可用 `systemctl --user restart xiugou-kuaichuan.service` 重新加载程序并刷新页面。

安装后在应用菜单搜索「修狗快传」，或运行 `xiugou-kuaichuan`。启动器会启动当前用户的服务并打开 [本地界面](http://127.0.0.1:17668/)。如需登录后直接访问该地址，可开启自动启动。

```bash
systemctl --user enable --now xiugou-kuaichuan.service
```

如果浏览器提示连接失败，运行 `systemctl --user start xiugou-kuaichuan.service` 后刷新页面。仍无法访问时，用 `journalctl --user -u xiugou-kuaichuan.service -n 30` 查看日志。

DEB 版将任务记录保存在 `~/.local/share/xiugou-kuaichuan/jobs.json`。从源码版切换时，请先停止旧服务，避免占用同一端口。安装包不会自动迁移旧记录。

卸载时先停止当前用户的服务。以下命令会保留下载文件和个人任务记录。

```bash
systemctl --user disable --now xiugou-kuaichuan.service
sudo apt remove xiugou-kuaichuan
```

### 构建与自动发版

从包含打包脚本和工作流的提交发布 GitHub Release（含预发布）时，[Linux DEB](https://github.com/spinor001/xiugou-kuaichuan/actions/workflows/linux-deb.yml) 会在 Ubuntu 22.04 上构建 amd64 包，解包运行下载测试，全部通过后向同一 Release 添加 `xiugou-kuaichuan-<标签>-amd64.deb` 和 `SHA256SUMS-linux`。已有同名附件不会被覆盖。标签请使用 `v1.5.0` 或 `v1.5.0-rc.1` 这样的版本号。仅推送标签或保存草稿不会触发上传。

- 试打包时，在 Actions → Linux DEB → Run workflow 选择分支。测试包保存在该次运行的 `linux-amd64` 附件中，保留 14 天，不修改 Release。
- 如果其他工作流用内置 `GITHUB_TOKEN` 创建 Release，[GitHub 不会自动触发下游发布事件](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/trigger-a-workflow)。请在创建 Release 成功后调用可复用工作流，传入对应标签。例如，创建 Release 的任务名为 `release` 且当前运行由版本标签触发时，在同级 `jobs` 下增加以下任务。

```yaml
linux:
  needs: release
  permissions:
    contents: write
  uses: ./.github/workflows/linux-deb.yml
  with:
    tag: ${{ github.ref_name }}
```

本地构建需要 Ubuntu amd64、`uv`（CI 使用 0.14.0）、`dpkg-deb`、`desktop-file-utils`、mpv 和 FFmpeg。在仓库根目录运行以下命令，产物位于 `dist/linux/`。升级依赖时同步更新 `packaging/requirements-amd64.txt` 中的版本和 wheel 校验值。

```bash
uv python install 3.12.16
./packaging/build-deb.sh v1.5.0
./packaging/test-deb.sh v1.5.0
```

### 从源码运行

在仓库根目录运行 `./run.sh`，打开 [本地界面](http://127.0.0.1:17668/)。首次运行会用 Python 3 创建虚拟环境并安装依赖。本机需要安装 FFmpeg、mpv、Zenity 和提供 `gio` 的 `libglib2.0-bin`。若当前 Python 没有可用的 libtorrent 预编译包，仍可使用常规 BT 下载。边下边播可另建 Python 3.12 环境，脚本会自动识别以下路径，也可通过 `XG_BT_PYTHON` 指定已安装 libtorrent 2.1.3 的 Python。

```bash
python3.12 -m venv .deps/bt-python
.deps/bt-python/bin/python -m pip install --only-binary=:all: -r requirements-bt.txt
./run.sh
```

### 下载与保存

每行粘贴一个地址。最多同时下载 3 个任务，直链并发上限按任务选择。HTTP 分段和续传依赖服务器支持 Range。暂停会通知下载进程保存进度，重启后未完成的任务需要点击继续。

- 自动识别 HTTP(S)、FTP、磁力链接、本地与在线 .torrent、.meta4、.metalink、.m3u8、.mpd 和 X 帖子。可解码包含受支持地址的常规 thunder:// 链接。BT 下载期间会上传，完成后停止做种。
- X 自动模式按附件顺序获取媒体，具体见上方公开 X 媒体说明。其他支持的视频网站也使用该模式。登录受限内容、DRM 和私有加速网络不在支持范围内。
- 默认保存到 ~/Downloads/修狗快传/ 下的独立任务目录。移除记录保留文件。任务记录包含原始链接（源码版默认保存在 `.data/jobs.json`），含临时凭证的地址请谨慎处理。仅下载可信、获授权的资源。
- 环境变量 DOG_PORT、DOG_DATA 和 DOG_DOWNLOADS 分别调整端口、状态目录和下载目录。服务仅监听本机。关闭浏览器不会停止后台下载。

## 验证

v1.5.0 在 Linux 上用 Chromium、mpv 和本地私有 BT 节点下载两集共 44,689,701 字节的合成视频。下载至 5 MiB 时已定位到第一集第 59 秒。完成后在同一播放会话跳回第 27 秒，切到第二集再返回，续播位置仍为第 27 秒。桌面网页在 1366 × 960 和 390 × 844 两种视口下测试了添加、限速、断点、换链、文件管理、校验和选集。目录选择器在自动化测试中返回临时测试目录。

v1.4.0 在 Linux 虚拟显示器中用 Chromium 控制本机 mpv，在私有回环 BT 节点上播放 80 秒、42,358,355 字节的合成视频。下载到 4,456,448 字节时已定位到第 59 秒，完成后可在同一播放会话跳回第 27 秒。受控种子限速 700 KiB/s，独立交替测试调度优化前后各 3 次，从发起读取到收到首个 1 MiB 的中位耗时由 8.97 秒降至 4.69 秒。跳转后收到首字节的中位耗时由 2.01 秒降至 1.04 秒，读取 512 KiB 均约 2.49 秒。此处计时不含磁链发现或播放器解码。

本地受控测试在服务端统计同时活动的响应，并逐字节检查输出。Linux 用 256 MiB 样本，Android Java 引擎用 160 MiB 样本，均测到 128 路。另用 8 MiB 文件模拟末段 503，Android 旧版传输 15,728,641 字节，新版 8,388,609 字节，均含 1 字节探测。测试数据来自本机，未做公网或迅雷对照测试。

运行 `.venv/bin/python -m unittest -v`。本地测试用 16 MiB 随机文件，每连接每 25 ms 发送 64 KiB，核对文件内容，另测暂停续传、无 Range 回退、链接分类和 HLS 合并解码。磁链测试由本机模拟 DHT 或 Tracker 提供节点地址，通过真实 aria2 做种和下载，逐字节校验文件，另测超时和补充 Tracker 的授权范围。

服务运行时用 `.venv/bin/python benchmark.py 'https://x.com/OpenAI/status/2135014448427565210/video/1'` 新建一次实际下载。脚本会额外保存一份文件。

旧版 X 下载的历史样本为 2720 × 1530、60 fps、78.35 秒的 MP4，176,182,948 字节。任务开始到下载进程退出 60.075 秒，含解析 7.167 秒，传输阶段 52.908 秒。传输均速 3.33 MB/s，全程均速 2.93 MB/s，aria2 每秒采样的最高报告值 5.99 MB/s。速度按十进制换算。详见 [逐秒记录](speed.csv)，最后一个采样点在进程退出前，最终大小以落盘文件为准。已用 FFmpeg 完整解码 4,701 帧及 AAC 音轨。没有同条件迅雷对照数据。
