# PektinoReel

将 [pektino.com](https://pektino.com/zh-CN)（X/Twitter 视频排行榜站）转成 Android 原生 App 的项目。**纯 Kotlin 原生实现，无 WebView 套壳**——数据抓取、视频解析、播放、预载全部原生完成。

## 特性

- 🎬 **原生 ExoPlayer 播放**（Media3 1.11.1），拒绝 WebView 播放器
- ⚡ **Media3 DefaultPreloadManager 预载**：仅当前视频和下个视频各预载前 10 秒（v3.9 起收敛，不再激进预载），竖滑近乎秒开
- 📺 **双展示形态**：瀑布流海报墙（StaggeredGrid 2 列）+ 全屏沉浸竖滑（TikTok 式）
- 🗂️ **站点页签全移植**：每日 / 每周 / 每月 / 所有时间 / 宝藏发掘 / 飙升 / 随机 / 收藏 / 下载（v3.8 起与源站导航同步；收藏与下载为本地持久化，原站收藏存 localStorage App 侧拿不到）
- 🎛️ **播放控制**：倍速 0.5x~3.0x、横竖屏切换、静音、进度条、收藏、下载到 `Download/pektino`
- 👆 **手势**：左右滑直接 seek（实时预览目标时间，松手生效）、单击呼出控制条、竖滑翻页
- ↩️ **位置记忆**：退出播放后回到正在观看的视频在瀑布流中的位置；Activity 被系统回收重建后也能恢复页签/形态/滚动位置
- 🕘 **观看历史 + 离线筛选器**：新增历史页签，默认只列"已缓存足够、断网可播"的条目，可切换全部历史 / 仅联网可播；每条标注已缓存大小（gridAdapter 徽标）
- 💾 **智能缓存**：SimpleCache 1024MB LRU + 以视频 ID 为稳定缓存键（URL 变体共用一份缓存）
- 🌐 **线路设置**：内置中转前缀重写 / HTTP / SOCKS 代理兜底

## 技术栈

| 项 | 值 |
|---|---|
| 包名 | `com.pektino.reel` |
| 技术栈 | Kotlin + ViewBinding（纯原生） |
| 依赖 | Media3/ExoPlayer 1.11.1 · OkHttp 4.12.0 · Coil 2.7.0 |
| AGP / Kotlin | 8.13.2 / 2.2.0，Gradle 8.13 |
| SDK | compileSdk 37 / minSdk 26 / targetSdk 35，abiFilters arm64-v8a |
| 数据源 | 站点 SSR 页面内嵌的 Next.js flight 数据 |

## 架构总览

```
┌────────────────────── 数据层 data/ ──────────────────────┐
│ SiteApi.kt         OkHttp 拉 SSR HTML → 解析 flight 数据  │
│                    两阶段新鲜直链解析（详情页二次解析）      │
│ VideoEntry.kt      条目模型（url/thumb/twimgId/dbId）      │
│ FavoriteStore.kt   本地收藏 filesDir/favorites.json        │
│ DownloadStore.kt   本地下载记录 filesDir/downloads.json    │
│ ProxySettings.kt   视频线路设置（中转前缀/HTTP/SOCKS）      │
└───────────────────────────────────────────────────────────┘
                          ↓ List<VideoEntry>
┌────────────────────── 下载层 download/ ──────────────────┐
│ VideoDownloader.kt  独立线程下载；API≥29 MediaStore 免权限  │
└───────────────────────────────────────────────────────────┘
                          ↓
┌────────────────────── 播放层 playback/ ──────────────────┐
│ PlayerPool.kt（Application 单例）                          │
│  ├ SimpleCache(1024MB LRU) ──共享──┐                      │
│  ├ DefaultPreloadManager          │ 同一份缓存             │
│  ├ ExoPlayer（单实例）←───────────┘                        │
│  ├ OkHttp 上游（无 Referer + 403 换桌面 UA 重试）          │
│  └ playAt()：立即用预载源秒开 + 后台解析新鲜直链换源        │
└───────────────────────────────────────────────────────────┘
                          ↓ attach(PlayerView) / playAt
┌────────────────────── UI 层 ui/ + 根包 ──────────────────┐
│ MainActivity    6 页签 × 双形态（瀑布流 / 沉浸竖滑）        │
│ PlayerActivity  全屏播放页（横竖屏/倍速/静音/收藏/下载）    │
│ GridAdapter / ReelAdapter / DownloadAdapter                │
└───────────────────────────────────────────────────────────┘
```

核心设计决策：

- **不用 WebView 抓取**：v1 用过 WebView + JS 注入方案，慢且预载不可控，已废弃。改为直接 HTTP 拉 SSR HTML 解析 flight 数据。
- **单 ExoPlayer + 单 SimpleCache**：所有页面共享一个 Player，通过 surface 挂载切换；PreloadManager 与 ExoPlayer 由同一个 Builder 创建，共享缓存与数据源工厂。
- **立即秒开 + 后台换源**：playAt 直接用预载 MediaSource 播放，同时后台解析新鲜直链，失败（403/404）时无缝换源重试。

## 关键机制（踩坑精华）

完整踩坑记录见 [PROJECT_MEMORY.md](PROJECT_MEMORY.md)（面向后续接手的开发者/Agent，含每个版本的具体改动与一行行真实踩过的坑）。几条最关键的：

1. **flight 数据解析**：Next.js flight 数据里所有引号是 `\"` 转义形式——必须先整体反转义再做括号配对，不能边扫边处理转义引号。
2. **twimg CDN 403**：请求带 `Referer: https://pektino.com/` 会被 CDN 直接拒绝。解法：全局禁用 Referer + 403 换桌面 UA 重试 + 播放前解析新鲜直链（思路移植自参考油猴脚本）。
3. **缓存键与 URL 解耦**：`setCustomCacheKey("v${dbId}")`，同一条视频即使 twimg 地址带不同 `?tag=` 变体也命中同一份缓存。
4. **TextureView 而非 SurfaceView**：ViewPager2 页面回收复用时 SurfaceView 表面定位错乱（画面只显示左侧一条）。
5. **控制条显隐动画坑**：Media3 PlayerView 默认开淡出动画，进度条（3dp 半透明）与文字行消失时间不同步，需 `app:animation_enabled="false"`。

## 构建

⚠️ **中文路径是坑**：工作区路径含中文时 Kotlin 编译 worker 会把路径转成乱码找不到源文件，必须复制到 ASCII 路径编译。

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-17"
$src = "<本项目目录>"
$dst = "C:\pektino-build"          # ASCII 构建目录

# 1. 镜像同步到 ASCII 路径
robocopy $src $dst /MIR /NFL /NDL /NJH /NJS /XD .git .gradle .kotlin .screenshots .vscode

# 2. 编译 debug 包（debug 签名可直接安装）
Set-Location $dst
gradle.bat assembleDebug --console=plain

# 3. 产物在 app/build/outputs/apk/debug/app-debug.apk
```

环境要求：JDK 17、Android SDK（compileSdk 37）、Gradle 8.13。产物为 debug 签名 APK，可直接 `adb install`。

## Releases

已发布版本（APK 见 [Releases](../../releases) 页，均为 arm64-v8a debug 签名包）：

| 版本 | 重点改动 |
|---|---|
| v2.9 | 控制条显隐去动画；seek 手势改左右滑直接触发；预载激进策略（前方 10 条×10s）；缓存扩到 1024MB |
| v3.0 | 缓存键改视频 ID（dbId），URL 变体共用缓存；404 自动清坏缓存换源 |
| v3.5 | 正式版：确认缓存机制全程正常（v3.1~v3.4 为诊断版本），恢复激进预载，移除诊断代码，保留单层 CacheDataSource 结构 |
| v3.6 | **退出播放回到正在观看的视频**：PlayerActivity 翻页时持续记录 lastEntry，MainActivity.onResume 按 dbId 定位并 scrollToPositionWithOffset 恢复（找不到时才回顶）；补齐 savedInstanceState 保存/恢复（页签/形态/滚动位置），修 Activity 被系统回收重建后回顶的问题 |
| v3.7 | **观看历史 + 离线筛选器**（用户需求）：新增 HistoryStore（filesDir/history.json，播放即记录，上限 200 条）+ 历史页签，与 SimpleCache 实时求交集：默认「筛选：离线」只列缓存字节数 ≥ 时长×100KB/s 的条目（断网可播），可切「筛选：全部」「筛选：联网」；历史条目徽标显示已缓存大小或"未缓存·需联网"。同批：① freshCache 加 30min TTL（过期重新解析，修遗留清单）；② PlayerActivity 进程死亡兑底（savedInstanceState 恢复播放列表/位置）；③ 解析器夹具测试（真实 SSR 快照 5 用例，JVM 单测需 `testImplementation("org.json:json:20240303")` 替换 android.jar 桩——否则 parse() 静默返回空，测试全假失败）；④ 零结果自诊断文案（解析为空提示站点改版+仓库地址）；⑤ R8 收缩（7.47MB→1.83MB）+ 正式签名（keystore.properties 可选注入，无则回退 debug）；⑥ GitHub Actions CI（JVM17+SDK 自动构建，tag 触发 Release 发布） |
| v3.9.0 | 下载页本地播放闪退修复（rankOf 越界 + 本地数据源分流）；历史页签按观看时间正/倒序排序；历史页滚动回顶修复；页签内容区左右滑切换页签；预载收敛为当前+下一条各前 10s；播放页新增「信息」弹窗（分辨率/码率/大小/名称/上传者，可选中复制，打开暂停、关闭自动播放）；返回页签偶发回顶修复 |
| v3.7.1~v3.7.3 | 稳定性修复：① 历史页点击闪退（页签状态数组少一槽越界）；② 筛选器移入历史页签内部；③ 沉浸模式切页签返回黑帧（ViewHolder 未就绪补挂）；④ 渲染异常自愈（不再出现半渲染纯黑）；⑤ 历史页滚动刷新回顶（本地页签误触发分页钩子，见 v3.7.3） |

## 参考项目

开发过程中参考了以下外部内容：

- **油猴脚本「Twitter排行榜：优化版」**（sleazyfork [#565582](https://sleazyfork.org/scripts/565582)，作者 Chris_C，MIT 许可）：解析新鲜直链、绕过 twimg 403 的思路来源。脚本副本保留在本仓库根目录 [`cf777f12-86ff-40bb-8346-81a046eede3d.js`](cf777f12-86ff-40bb-8346-81a046eede3d.js)，仅作开发参考存档，版权归原作者。
- 文件夹pektino-hghubx-source内pektino.json是针对HGhubX的一个源编辑，以后如果升级可以复制地址链接https://raw.githubusercontent.com/TonyCandy/pektino-reel/main/pektino-hghubx-source/pektino.json

除此之外项目无其他外部拉取的库或代码；所有依赖均通过 Gradle 坐标管理（见 `app/build.gradle.kts`），如后续引入 vendored 代码会同步备份到本仓库。

## 免责声明

本项目为第三方开源客户端，仅用于学习 Android 原生开发技术（Media3 预载管理、缓存架构、手势交互等）。视频内容均来自第三方站点及其用户上传，与本仓库无关。请遵守所在地区法律法规使用。

## License

MIT
