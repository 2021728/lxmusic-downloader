# LX Music Downloader · 洛雪音源音乐下载器

<img src="docs/icon.png" width="88" align="right" alt="icon" />

Android(minSdk 29) + Windows 的 Material 3 音乐下载器：**宿主加载用户导入的洛雪自定义音源脚本获取音频 URL**，用网易云 API 获取元数据/歌词/封面/歌单，提供带音质回退链的分段下载、正确的 MP3/FLAC 标签写入与**独立核验**。

Kotlin Multiplatform + Compose Multiplatform。

![Windows](docs/windows.png)
![Android](docs/android.png)

> ⚠️ 本应用**不内置任何音源脚本、不提供任何音频内容**。它只是下载管理器：在线内容全部由你自己导入的音源脚本提供。请遵守你所在地区的法律与各平台服务条款，仅用于个人合法用途。

## 下载

在 [Releases](https://github.com/2021728/lxmusic-downloader/releases) 页面获取最新版：

| 平台 | 文件 | 说明 |
|---|---|---|
| Windows | `LXMusicDownloader-1.0.5.msi` | 安装包，含内置 JRE，无需装 Java |
| Windows | `lxmusic-windows-portable-1.0.5.zip` | 解压双击 `LXMusicDownloader.exe` 即可 |
| Android | `lxmusic-android-1.0.5.apk` | 已签名 release 包，minSdk 29（Android 10+） |

首次启动音源列表为空，请到「音源管理 → 导入音源脚本」选择 `.js` 文件。

## 目录结构

```
:core        纯 Kotlin 后端（无 Compose / 无 Android Context）
:app         Compose Multiplatform UI（commonMain）+ Windows 入口（desktopMain）
:app-android Android 入口（Activity + MediaStore 装配）
```

`:core` 分层：

| 包 | 内容 |
|---|---|
| `source` | QuickJS 沙箱 `SourceHost`、洛雪协议 runtime、`SourceRegistry`、`SourceResolver`（回退链模式 A/B） |
| `download` | `DownloadEngine`（探测 / 分段 / 动态重分段 / 单飞刷新 / 状态机）、`SegmentationCoordinator`、`UrlRefresher` |
| `db` | SQLDelight 任务表 `SqlDelightTaskStore`（桌面 SQLite 文件 / Android 系统 SQLite） |
| `metadata` | `JaudiotaggerTagWriter`、`CoverFrameWriter`（自研 APIC / PICTURE 注入）、`IndependentTagReader`（手写 ID3v2.3/2.4 + VorbisComment 解析）、`MetadataVerifier`、命名模板 |
| `netease` | WEAPI 加密、账号/歌单/歌词/封面，**不含音频取址** |
| `net` | `AudioUrlValidator`（HEAD / `Range: bytes=0-0` + Content-Type 校验） |

## 构建

环境：JDK 21、Android SDK（compileSdk 37.1，minSdk 29）、Gradle 9.6。

```bash
# 单元测试（55 个用例，含真实 QuickJS 沙箱、社区脚本加载、封面帧注入、任务表持久化）
gradle :core:jvmTest

# Windows 直接跑
gradle :app:run

# Windows 分发（app-image + MSI，需要 WiX 3.14 在 PATH）
gradle :app:collectDistLib
jpackage --type app-image --name LXMusicDownloader --app-version 1.0.0 \
  --vendor LXMusic --input app/build/dist/lib --main-jar app-desktop.jar \
  --main-class app.lxmusic.desktop.MainKt --dest dist
jpackage --type msi --app-image dist/LXMusicDownloader --name LXMusicDownloader \
  --app-version 1.0.0 --vendor LXMusic --dest dist --win-menu --win-shortcut

# Android（签名信息走环境变量，密钥不入库）
export LX_RELEASE_KEYSTORE=/path/your.jks LX_RELEASE_STORE_PASSWORD=*** \
       LX_RELEASE_KEY_ALIAS=lxmusic LX_RELEASE_KEY_PASSWORD=***
gradle :app-android:assembleRelease
```

桌面 UI 无人值守截图（调试钩子）：`JAVA_TOOL_OPTIONS="-Dlxmusic.screenshot=/tmp/ui.png" gradle :app:run`

## 实现状态

### 已实现并有验证

- **沙箱**：每脚本独占 QuickJs（`limitedParallelism(1)`）；`lx` 只注入 request/on/send(+utils)，`__lxHost` 不外泄；inited 前拒绝请求；单脚本崩溃隔离；`info.type == null` 容忍；`lx.request` 失败以 err 回调。
- **回退链**：模式 A/B 候选序列有断言；只请求音源声明过的档位；入队静态预判；`flac` 编码参数仅 lossless/hires。
- **下载引擎**：Range 支持判定与单连接降级；动态重分段（窃取最大剩余段后半段）；403 单飞刷新（5 并发 → 1 次请求）；逐候选失败原因；3s 落库；按 `segmentStateJson` 断点续传。
- **持久化**：SQLDelight 任务表，桌面落 SQLite 文件、Android 用系统 SQLite；重启后未完成任务回到队列并可续传。
- **标签**：Jaudiotagger 写文本 + 自研注入封面（两端同一路径，不依赖 `javax.imageio`）；独立解析器回读核验，缺 `ALBUMARTIST` 判失败，失败保留文件并给出具体项。
- **网易云**：Cookie 导入 + **扫码登录**（本地渲染二维码、2s 轮询 800/801/802/803）、歌单/详情/歌词合并 LRC、封面下载转 JPEG、**粘贴歌单链接直接解析**（`#/playlist?id=`、`/playlist/xxx`、纯 ID）。
- **UI**：四页面 + 断点驱动导航（Compact 底部栏 / 否则 NavigationRail，Expanded 歌单双栏）、七态任务卡、降级徽标。
- **平台**：Windows 打包 exe + MSI 实机启动；Android release APK 签名安装启动（PCT-AL10 / API 29）。

### 已知限制

1. **封面尺寸**：按设置写入声明尺寸，不从 JPEG 内解析真实宽高（图源已按尺寸缩放）。
2. **Android 落盘**：先写缓存 → 写标签 → 核验 → 拷入 `MediaStore.Downloads` 并解除 `IS_PENDING`（非 FD 直写）。
3. **未实现**：WorkManager 后台任务与通知聚合、桌面托盘通知、二维码登录、关于页合规文案、ffprobe 双基线、CI 四类样本。
4. **构建期绕过**：`com.android.kotlin.multiplatform.library` 无法表达 compileSdk 次版本，`:app` 跳过 AAR 元数据校验（最终 APK 由 `:app-android` 以 37.1 编译）；MSI 构建跳过 WiX ICE 校验。

## Windows 排障

便携版解压后如果弹出 **Failed to launch JVM**：

1. **先解除锁定**：右键 zip → 属性 → 勾选「解除锁定」→ 重新解压；或解压后在该目录执行 `Get-ChildItem -Recurse | Unblock-File`。
2. **用备用启动**：双击 `启动（启动器失败时用）.bat`，它绕开 jpackage 启动器，直接调用内置 JRE，并保留控制台报错。
3. **看诊断**：双击 `诊断.bat`，生成 `诊断日志.txt`（内置 Java 版本、`--selftest` 结果、系统信息）。
4. **改用 MSI**：安装版不经过 zip 的锁定标记，通常最省事。

## 更新记录

### v1.0.5

- **修复**：音源脚本读不到登录态。`lx.currentScriptInfo.rawScript` 之前是空串，且没把登录 Cookie 交给脚本；现在 rawScript 传真实脚本，并把 `MUSIC_U; __csrf` 注入头部 `@wy_cookie`（脚本已自配 Cookie 则保留），登录成功后自动重载脚本
- **修复**：聚合脚本取址超时从 30s 提到 60s（否则报「脚本未返回结果」）
- **修复**：手机竖屏网易云页不渲染歌曲区，粘贴歌单链接后看不到结果；改为上下排布
- **修复**：统一 HTTP 客户端补浏览器 UA（部分音频 CDN 对默认 UA 回 403）
- **验证**：69 个单测全绿；引擎端到端（本地 HTTP + 真实 MP3）标签写入与独立核验 `ok=true`；真机 URL 解析列出歌曲

### v1.0.4

- **修复**：扫码登录在手机确认后被判 8821。对齐 [Mei](https://github.com/ljyh223/Mei) 的 `QrLoginClient`：Cookie 头固定带 `os=pc; appver=3.1.17`、UA 改 macOS Chrome 125、803 同时读响应体 `cookie`、轮询 1.2s。实测 `Waiting → Scanned → Authorized`
- **新增**：登录态持久化（保存 `MUSIC_U; __csrf`，启动自动恢复并拉歌单）
- **改进**：真被风控时弹窗直接给出「改用 Cookie 导入」的具体步骤

### v1.0.3

- **新增**：网易云**扫码登录**——本地生成二维码（zxing 出矩阵，Compose Canvas 绘制，不把二维码上传给任何服务），2 秒轮询扫码状态，授权后自动写入会话 Cookie 并拉歌单
- **新增**：**粘贴歌单链接直接解析**——支持 `music.163.com/#/playlist?id=`、`/playlist/xxx`、`y.music.163.com/m/playlist?id=`、纯数字 ID；非歌单链接（如 `song?id=`）会明确拒绝
- **新增**：应用图标（Android mipmap 五档 + Windows ICO 六档），窗口与安装包均带图标
- **修复（严重）**：WEAPI 的 `encSecKey` 被补到 258 位（模数常量带前导 `00`），而网易云只接受 256 位十六进制 → 所有 weapi 接口返回 **HTTP 200 空响应**。修正后扫码登录、账号、歌单接口全部可用（联网实测拿到 unikey 并轮询到 `Waiting`）
- **改进**：weapi 错误信息带上 HTTP 状态码、响应长度与正文片段，便于定位

### v1.0.2

- **修复（严重）**：Windows 打包版启动弹 `Failed to launch JVM`。根因：`org.jetbrains.compose.runtime:runtime-desktop`（4.9KB 空壳）与 `androidx.compose.runtime:runtime-desktop`（811 个 class 的真实现）**同名**，收集运行时 jar 时被静默覆盖，启动即 `NoClassDefFoundError: androidx/compose/runtime/Composer`。现按 group 重命名，类路径 83 个 jar
- **改进**：便携版内置 `java.exe`，新增 `启动（启动器失败时用）.bat` 与 `诊断.bat`；桌面入口支持 `--selftest`
- **验证**：解压发布 zip → 双击 exe → 主窗口「洛雪音源音乐下载器」正常打开；`--selftest` 输出 java / quickjs / sqlite 均可用

### v1.0.1

- **修复**：沙箱缺少 `console` / `setTimeout` / `clearTimeout` / `Buffer`，导致社区脚本一启动就 `ReferenceError: 'console' is not defined`
- **修复**：`SourceRegistry.restore()` 只登记条目、不执行脚本，重启后所有音源停在「未加载」；现在启动即并发加载
- **改进**：脚本执行异常带上文件名 `source.js`；未收到 inited 时提示「可能不是洛雪格式音源脚本」
- **验证**：4 个真实社区脚本（默认聚合 / 星澜 v4.0.1 / 星澜 v3.1.2 / GD 音乐台）全部就绪，Android 真机截图确认「状态：就绪」

### v1.0.0

- 首个可分发版本

## 免责声明

本项目仅供学习与个人备份用途。作者不提供、不托管、不分发音源脚本与任何音频内容，不对第三方脚本的行为负责。请勿用于商业用途或二次分发受版权保护的内容。
