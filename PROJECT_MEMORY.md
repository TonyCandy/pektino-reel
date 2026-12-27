# PektinoReel 项目记忆（Agent 快速上手文档）

> 把 pektino.com（X/Twitter 视频排行榜站）转成 Android APK。本文档面向后续接手的 agent / 开发者，读完即可理解架构、关键坑和构建流程，无需重新踩坑。

---

## 1. 项目概述

| 项 | 值 |
|---|---|
| 包名 | `com.pektino.reel` |
| 技术栈 | Kotlin + ViewBinding，**纯原生**（无 WebView 套壳） |
| 依赖 | Media3/ExoPlayer 1.11.1、OkHttp 4.12.0、Coil 2.7.0 |
| AGP / Kotlin | 8.13.2 / 2.2.0，Gradle 8.13（Trae 自带） |
| SDK | compileSdk 37 / minSdk 26 / targetSdk 35，`abiFilters += "arm64-v8a"` |
| 数据源 | `https://pektino.com/zh-CN` SSR 页面内嵌的 Next.js flight 数据 |
| 产物命名 | `pektino-reel-v{N}-arm64.apk`（工作区根目录） |

用户硬性要求：
- 必须原生 ExoPlayer 播放，禁止依赖 WebView 播放器
- 预加载必须用 Media3 `DefaultPreloadManager`，前方 10 条各预载前 10 秒（`PreloadStatus.specifiedRangeLoaded(10_000L)`）
- 双展示形态：瀑布流海报墙 + 全屏沉浸竖滑（TikTok 式）
- 站点页签全部移植：每日/每周/每月/所有时间/收藏/下载（共 6 个；收藏与下载均改本地持久化，原站收藏是 localStorage）
- 播放控制：倍速 0.5x~3.0x、横竖屏、静音、进度条、收藏
- 竖屏显示状态栏、横屏隐藏（沉浸）

---

## 2. 架构总览

```
┌────────────────────── 数据层 data/ ──────────────────────┐
│ SiteApi.kt                                                │
│  ├ fetch(route,page)  OkHttp 拉 SSR 页面 HTML（3 次重试）  │
│  ├ parse(html)        flight 数据 → initialItems JSON 数组│
│  ├ resolveFreshUrl()  两阶段新鲜直链（详情页二次解析）      │
│  └ extractTwimgUrl()  ld+json contentUrl → mp4 正则        │
│ VideoEntry.kt         条目模型（url/thumb/twimgId/dbId）   │
│ FavoriteStore.kt      本地收藏 filesDir/favorites.json     │
│ DownloadStore.kt      本地下载记录 filesDir/downloads.json  │
│ ProxySettings.kt      视频线路设置（中转前缀/HTTP/SOCKS）  │
└───────────────────────────────────────────────────────────┘
                          ↓ List<VideoEntry>
┌────────────────────── 下载层 download/ ──────────────────┐
│ VideoDownloader.kt    app 级单例，独立线程下载到 Download/pektino │
│  API≥29 MediaStore.Downloads 免权限 / API26-28 需 WRITE_EXTERNAL_STORAGE │
└───────────────────────────────────────────────────────────┘
                          ↓ List<VideoEntry>
┌────────────────────── 播放层 playback/ ──────────────────┐
│ PlayerPool.kt（Application 单例，ReelApp.init 启动）       │
│  ├ SimpleCache(1024MB LRU) ──共享──┐                      │
│  ├ DefaultPreloadManager          │ 同一个缓存             │
│  ├ ExoPlayer（单实例）←───────────┘                        │
│  ├ 预载策略：+1..+10→各10s / -1→3s / 其余不预载            │
│  ├ OkHttp 上游（无 Referer！+ 403 换桌面 UA 重试）         │
│  ├ playAt()：后台线程解析新鲜直链 → 主线程播放             │
│  └ onError 回调（HTTP 状态码 → 中文提示）                  │
└───────────────────────────────────────────────────────────┘
                          ↓ attach(PlayerView) / playAt
┌────────────────────── UI 层 ui/ + 根包 ──────────────────┐
│ MainActivity   6 页签 × 双形态（GRID 瀑布流 / REEL 沉浸）  │
│ PlayerActivity 全屏播放页（横竖屏/倍速/静音/收藏/进度/下载）│
│ WebViewActivity 打开原站                                  │
│ GridAdapter    StaggeredGrid 2 列瀑布流                   │
│ ReelAdapter    竖滑页适配器（共享单 Player 的 surface 管理 + 手势）│
│ DownloadAdapter 下载记录卡片                              │
└───────────────────────────────────────────────────────────┘
```

关键设计决策：
- **不用 WebView 抓取**：v1 用过（WebView + JS 注入抓地址），慢且不可靠，已废弃。改为直接 HTTP 拉 SSR HTML 解析 flight 数据。
- **单 ExoPlayer + 单 SimpleCache**：所有页面共享一个 Player，通过 surface 挂载切换；PreloadManager 与 ExoPlayer 由同一个 `DefaultPreloadManager.Builder` 创建（`build()` + `buildExoPlayer()`），共享 MediaSourceFactory 和缓存。
- **收藏在本地**：原站收藏存浏览器 localStorage，服务端无数据，App 用 `filesDir/favorites.json` 持久化。

---

## 3. 文件职责速查

```
app/src/main/java/com/pektino/reel/
├─ ReelApp.kt            Application，启动时 PlayerPool.init(this)
├─ MainActivity.kt       6 页签(tabStates[6]) × 2 形态(Mode.GRID/REEL)
│                        loadTab/renderTab/attachCurrentHolder/playIfChanged
│                        线路设置弹窗 showProxyDialog、退出清缓存开关
│                        DL_TAB=5 下载页签（DownloadStore + DownloadAdapter）
├─ PlayerActivity.kt     全屏播放：竖滑 ViewPager2 + 顶栏控制 + 底部两行控制层
│                        applyBars()：竖屏显示/横屏隐藏系统栏
│                        ReelAdapter(showController=true)，onDownload→VideoDownloader
├─ WebViewActivity.kt    打开原站
├─ data/
│  ├ SiteApi.kt          ★核心：页面抓取 + flight 解析 + 新鲜直链
│  ├ VideoEntry.kt       条目模型；toMediaItem(overrideUrl) 构建 MediaItem
│  │                     （本地 content:/file:/绝对路径绕过 ProxySettings.rewrite）
│  ├ FavoriteStore.kt    本地收藏（dbId 集合 + JSON 持久化）
│  ├ DownloadStore.kt    本地下载记录（JSON 持久化：直链/信息/文件名/uri/时间）
│  └ ProxySettings.kt    relayPrefix / proxyType(http|socks) / host / port
│                        rewrite(url) 中转重写；buildProxy() 给 OkHttp
├─ download/
│  └ VideoDownloader.kt  app 级单例；独立线程；API≥29 MediaStore.Downloads 免权限
│                        文件名 作者_视频ID_yyyyMMdd_HHmmss.mp4；写 Download/pektino
├─ playback/
│  └ PlayerPool.kt       ★核心：单例播放池（预载/缓存/网络/错误映射）
└─ ui/
   ├ GridAdapter.kt      瀑布流（Coil 加载 gridThumb，webp 小图）
   ├ ReelAdapter.kt      竖滑页；activePosition 决定谁持有 surface + SeekHelper 手势
   └ DownloadAdapter.kt  下载记录卡片（复制直链/复制信息/播放本地/删除）

app/src/main/res/layout/
├─ activity_main.xml     topBar + tabBar(包在 HorizontalScrollView 内可横滚)
│                        + content(gridRecycler/reelPager/loading/empty/downloadRecycler)
├─ activity_player.xml   pager + topBar(返回/标题/收藏/倍速/静音/横竖屏)
├─ item_grid.xml         瀑布流卡片（封面/时长/账号/收藏数/心形）
├─ item_reel.xml         PlayerView(texture_view + fit + 自定义控制层 + animation_enabled=false)
│                        + seekHint（屏幕中央徽章）；底部信息文字 v2.8 已彻底删除
├─ view_player_controls.xml  ★Media3 自定义控制层：两行（进度条整行 / 控件行）
├─ item_download.xml     下载记录卡片
└─ dialog_proxy.xml      线路设置弹窗
```

---

## 4. 关键机制与代码

### 4.1 flight 数据解析（最容易踩的坑）

pektino 是 Next.js SSR 站，视频数据藏在 HTML 的 flight 数据里，形如：

```
...\"dic\":\"$16:props:...\",\"initialItems\":[{\"id\":740042,\"url\":\"https://video.twimg.com/...\"...
```

**两个致命细节**（做错必然解析为空）：
1. 所有引号是 `\"` 转义形式——必须先**整体反转义**再做括号配对，不能边扫边处理转义引号；
2. 截取起点要定位到 `"initialItems":` 之后的第一个 `[`。

```kotlin
private val KEY = "\\\"initialItems\\\":"      // Kotlin 字面量 = \"initialItems\":"
private val ESCAPE = Regex("\\\\(.)")          // \" → " 等整体反转义

fun parse(html: String): List<VideoEntry> {
    val keyIdx = html.indexOf(KEY)
    if (keyIdx < 0) return emptyList()
    val after = html.substring(keyIdx + KEY.length)
    val lb = after.indexOf('[')                 // 定位数据数组起点
    if (lb < 0) return emptyList()
    val un = ESCAPE.replace(after.substring(lb), "$1")   // 先反转义
    // 标准括号配对扫描（inString 状态机 + depth 计数）→ JSONArray → VideoEntry
}
```

验证方式：`https://pektino.com/zh-CN/{weekly,monthly,all}` 四个页面结构完全一致（已实测各 50 条）。解析出空时 fetch 会当作失败重试 3 次（带退避）。

页签路由：每日=`/zh-CN`、每周=`/zh-CN/weekly`、每月=`/zh-CN/monthly`、所有时间=`/zh-CN/all`；分页 `?page=N`（N≥2）。

### 4.2 twimg CDN 403 问题（血泪史，勿重蹈）

**现象**：封面（pbs.twimg.com）正常显示，视频（video.twimg.com）报 403。

**根因**：请求带了 `Referer: https://pektino.com/`——twimg CDN 对带外站 Referer 的请求直接拒绝。
**铁证**：参考油猴脚本（sleazyfork 565582），作者注释原文"强制全局禁用 Referer (解决403的关键)"，脚本注入 `<meta name="referrer" content="no-referrer">`。

**修复三件套**（都在 PlayerPool.kt）：
1. OkHttp 请求**绝对不带 Referer**；
2. 403 时拦截器自动换桌面 Chrome UA 重试一次；
3. 播放前两阶段解析新鲜直链（旧链接会过期）：

```kotlin
// SiteApi.resolveFreshUrl(entry)：请求 https://pektino.com/movie/{dbId} 详情页
// 提取优先级与油猴脚本一致：
//   ① ld+json 的 contentUrl（最准） → ② video.twimg.com/*.mp4 正则 → ③ 任意 twimg 链接
// 结果按 dbId 内存缓存；失败返回 null，走原链接

// PlayerPool.playAt(entry)：后台线程解析 → 主线程 playAtInternal
//   freshUrl != entry.url 时直接 setMediaItem(entry.toMediaItem(freshUrl))
```

注意：曾经误判为"video.twimg.com 被墙"——用户实测手机挂代理后能收到 403，说明**连接是通的，是服务器拒绝**。遇到"视频放不出"先看具体 HTTP 状态码再下结论。

错误信息精确映射（onPlayerError）：
- 403 → 提示换代理出口节点（美国/日本/新加坡）
- 404 → 提示刷新列表（链接过期）
- 超时/连接失败 → 提示检查代理

### 4.3 PlayerPool（单例播放池）

```kotlin
// init(context)：SimpleCache(cacheDir, LRU 1024MB, StandaloneDatabaseProvider) + rebuildPlayer()
// rebuildPlayer()：
//   OkHttp(无 Referer, 403 重试拦截器, 可选代理) → OkHttpDataSource.Factory(UA)
//   → CacheDataSource.Factory → DefaultPreloadManager.Builder(ctx, statusControl)
//       .setCache(同一个 cache).setDataSourceFactory(...).build()      → preloadManager
//       .buildExoPlayer()                                             → player（共享缓存）
// 预载策略 TargetPreloadStatusControl：
//   rankingData 就是列表位置 Int；dist = ranking - currentRank
//   dist in 1..10 → specifiedRangeLoaded(10_000L)（前方10条各预载前10s，v2.9 起激进策略）
//   dist==-1 → 3_000L；else → NOT_PRELOADED
// playAt(entry)：
//   rankOf(entry) → pm.setCurrentPlayingIndex(rank)
//   pm.getMediaSource(item) 非空 → setMediaSource(source, resetPosition=true)
//                              否则 → setMediaItem(item)
//   prepare() + play()
```

Media3 1.11.1 API 细节（源码核实过）：
- `getMediaSource(MediaItem)` 返回**可空**，必须空值回退
- `handleAudioBecomingNoisy` 是 `ExoPlayer.Builder` 的方法，player 实例上没有
- `addToPlaylist` 已做 try/catch + 主线程化——**预加载任何异常绝不影响 UI 展示**

实际核心代码（`PlayerPool.rebuildPlayer()` 中的状态控制 + 数据源）：
```kotlin
private const val PRELOAD_NEXT_MS = 10_000L
private const val PRELOAD_PREV_MS = 3_000L
private const val PRELOAD_FORWARD_COUNT = 10          // 向前预载条数
private const val CACHE_MAX_BYTES = 1024L * 1024 * 1024

val statusControl = object : TargetPreloadStatusControl<Int, DefaultPreloadManager.PreloadStatus> {
    override fun getTargetPreloadStatus(rankingData: Int): DefaultPreloadManager.PreloadStatus {
        val distance = rankingData - currentRank
        return when {
            distance in 1..PRELOAD_FORWARD_COUNT ->
                DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PRELOAD_NEXT_MS)
            distance == -1 ->
                DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(PRELOAD_PREV_MS)
            else -> DefaultPreloadManager.PreloadStatus.PRELOAD_STATUS_NOT_PRELOADED
        }
    }
}
// 关键：preloadManager 与 ExoPlayer 必须由同一个 Builder 产出，共享 cache + dataSourceFactory
val builder = DefaultPreloadManager.Builder(ctx, statusControl)
    .setCache(cache!!)
    .setDataSourceFactory(CacheDataSource.Factory().setCache(cache!!).setUpstreamDataSourceFactory(upstream))
preloadManager = builder.build()
player = builder.buildExoPlayer()
```

#### 4.3.1 缓存语义（下一位 agent 解释给用户用，用户曾逐字问过）

- SimpleCache 是**按字节区间(span)缓存**，不是按整文件：一个视频"前 10s 在缓存、后 5s 不在"是正常中间态。
- 预载与播放共用**同一个** `CacheDataSource.Factory` + 同一份 SimpleCache → 预载写入的字节，播放时直接命中，**不会重复请求**。
- 从瀑布流重新点开同一个视频 → `playAt → setMediaItem + prepare` → CacheDataSource 命中已缓存区间，从本地读，不发网络。
- **缓存键（v3.0 起）**：网络视频用 `setCustomCacheKey("v${dbId}")`，与 URL 字符串解耦——同一条视频即使 twimg 地址带不同 `?tag=`/分辨率变体，也命中同一份缓存；本地文件（content:/file:）**不设键**，避免本地播放串到同一缓存槽。
- 仍会重新拉网络的情况：
  ① 该 dbId 的缓存被主动清掉（404 换源时 `cache.removeResource("v${dbId}")`，见 PlayerPool.onPlayerError）；
  ② 被 LRU 淘汰（超 1024MB 最久未用先删）或手动开启"退出清缓存"。

关键代码（`VideoEntry.toMediaItem`）：
```kotlin
val isLocal = raw.startsWith("content:") || raw.startsWith("file:") || raw.startsWith("/")
val effective = if (isLocal) raw else ProxySettings.rewrite(raw)
val b = MediaItem.Builder().setUri(effective)
if (!isLocal && dbId > 0) b.setCustomCacheKey("v$dbId")   // ★ 稳定缓存键，URL 变体共用一份
```
- 预载只保证开头 N 秒；播放开始后 ExoPlayer 加载器**持续按播放进度下载后续并写回缓存**，播到预载末尾不会断档。
- 滑动窗口：`setCurrentPlayingIndex` 每次翻页重新评估 ±窗口；窗口外停止预载，但**已写入缓存的数据不删**，往回滑依旧秒开。

### 4.4 surface 挂载（ViewPager2 竖滑共享单 Player）

正确姿势（ReelAdapter）：
```kotlin
var activePosition = -1
fun setActive(pos: Int) { activePosition = pos }
fun attachIfCurrent(holder, pos) = if (pos == activePosition) PlayerPool.attach(pv) else PlayerPool.detach(pv)
// onViewAttachedToWindow: pos==activePosition → attach
// onViewDetachedFromWindow / onViewRecycled: detach
// 调用方（Activity）：pager.post { setCurrentItem; attachCurrentHolder(pos); playIfChanged }
// attachCurrentHolder 用 rv.findViewHolderForAdapterPosition(pos) 拿 holder
```
错误的姿势（v2.1 踩过）：扫描 `rv.childCount` 比对 `getChildAdapterPosition`——首帧拿不到 surface，播放页黑屏。

**画面错位坑**：item_reel.xml 必须用 `app:surface_type="texture_view"`。SurfaceView 在 ViewPager2 页面回收复用时表面定位错乱（用户实测"画面只显示左侧一点点，右边黑屏"）。TextureView 在 View 层级内渲染，无此问题。

### 4.5 页签与形态切换（防空白）

v2.4 的加固原则：
- **每个页签复用同一个 ReelAdapter**（`reelAdapters: HashMap<Int, ReelAdapter>`），绝不每次 renderTab 都 new——重建 adapter 是 ViewPager2 空白的典型诱因
- `renderTab(idx)` 开头守卫：`idx != currentTab` 时只静默刷新缓存 adapter，绝不碰当前 UI
- loadTab 回调整体 try/catch，顺序为：更新 state → `renderTab(idx)`（先出 UI）→ `PlayerPool.addToPlaylist`（后预载，已隔离异常）
- 失败一定上屏：emptyView 显示"加载失败：原因\n\n点击重试"，不会静默空白

### 4.6 系统栏（edge-to-edge）

- 全局：`WindowCompat.setDecorFitsSystemWindows(window, false)` + `ViewCompat.setOnApplyWindowInsetsListener`，顶栏 paddingTop=statusBars+cutout、内容 paddingBottom=navBars
- PlayerActivity：`applyBars()`——竖屏 `controller.show(systemBars())`，横屏 `controller.hide(...)` + `BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE`
- PlayerActivity Manifest 配了 `configChanges="orientation|screenSize|keyboardHidden|uiMode"`，旋转不重建，`landscape` 状态不丢失

### 4.7 视频线路设置（ProxySettings）

用户的手机走代理时 App 无需配置即可用；若代理分流规则没覆盖 video.twimg.com，App 内置兜底：
- `relayPrefix`：URL 前缀重写（需自建反代）
- HTTP/SOCKS 代理：`buildProxy()` 接入 OkHttp（播放层）与 SiteApi（列表层）
- 保存后 `PlayerPool.rebuild()` 释放重建（SimpleCache 保留）

### 4.8 播放界面 UI 与手势控制（v2.7~v2.9 演进后的最终形态）

播放页 [activity_player.xml] 从底到顶三层叠加：
1. **视频竖滑层**（ViewPager2 竖向）：每页一个 `PlayerView`，全屏、`resize_mode="fit"`（完整显示不裁切），`surface_type="texture_view"`（ViewPager2 复用必选，见 4.4）。底部信息文字 v2.8 已彻底删除，只留 `seekHint` 徽章（屏幕中央，默认 gone）。
2. **底部两行控制层**（[view_player_controls.xml]，通过 `app:controller_layout_id` 注入）：**顶栏与控制条是两套独立显隐体系**——顶栏永远在，单击画面只控制底部这条。
3. **顶栏**（[activity_player.xml]）：始终显示，`← 返回 | 标题(1/20 · 作者 · 0:15 · 128收藏) | ♡/♥收藏 | 倍速 | 静音 | 横竖屏`。

#### 4.8.1 自定义控制层的 Media3 约定（做错控件就不响应）

Media3 的 `PlayerControlView` 通过**固定资源 ID 自动绑定功能**，自定义布局必须用 `@id/`（不是 `@+id/`）引用这些 ID：

| ID | 类型 | 自动绑定的功能 |
|---|---|---|
| `@id/exo_progress` | `DefaultTimeBar` | 进度条（可拖） |
| `@id/exo_play_pause` | `AppCompatImageButton` | 播放/暂停（**必须用 AppCompatImageButton 才能换图标**，普通 ImageButton 不切图） |
| `@id/exo_position` / `@id/exo_duration` | `TextView` | 当前时间 / 总时长 |

自定义按钮（如下载）用 `@+id/btnDownload`，在 `ReelAdapter.onBindViewHolder` 里 `findViewById` 手动绑点击。控制器在 PlayerView 构造时即 inflate，所以绑定时机可靠。

v2.8 后的两行布局（[view_player_controls.xml] 实际结构）：
```xml
<LinearLayout layout_gravity="bottom" background="@drawable/bg_reel_gradient" orientation="vertical">
    <!-- 第一行：整行进度条 -->
    <DefaultTimeBar android:id="@id/exo_progress" layout_width="match_parent"
        app:bar_height="3dp" app:played_color="#FF4D6D" app:scrubber_color="#FFFFFF" ... />
    <!-- 第二行：▶ 0:05 / 0:15  [下载] -->
    <LinearLayout orientation="horizontal">
        <AppCompatImageButton android:id="@id/exo_play_pause" .../>
        <TextView android:id="@id/exo_position"/> <TextView text="/"/> <TextView android:id="@id/exo_duration"/>
        <TextView android:id="@+id/btnDownload" text="下载" .../>
    </LinearLayout>
</LinearLayout>
```

**显隐动画时间差坑（v2.9 修）**：两行本是同一层，但 Media3 默认 `animation_enabled=true`，隐藏时整层做淡出动画——进度条（3dp、半透明）动画过 1/3 就肉眼不可见，第二行（纯白文字）要到末尾才消失，造成"进度条先消失"的错觉。修复：`item_reel.xml` 的 PlayerView 加 `app:animation_enabled="false"`，两行**同一帧显/隐**（无过渡动画）。若日后想要"整体向下滑出"的动感，需自己接管：关动画 + 给底部容器加 id + 自管显隐计时与位移动画。

#### 4.8.2 seek 手势：左右滑直接触发（v2.9，替换了 v2.7 的长按）

`ReelAdapter.SeekHelper`（定义在 `ui/ReelAdapter.kt`）。逻辑：

1. `ACTION_DOWN` 记录起点 `downX/downY`，不立即取播放时间（避免单击也触发）；
2. 首次有效移动超过系统触摸阈值（`ViewConfiguration.scaledTouchSlop`，约 8dp）时**判定方向**：`dx ≥ dy` → 认定左右滑，**此刻**取 `player.currentPosition` 作为 `startMs` 进入 armed；`dy > dx` → 放行给 ViewPager2 翻页；
3. armed 期间每次移动只更新屏幕中央 `seekHint`（`目标时间 / 总时长 ±Ns`），**视频不跳变**；同时 `requestDisallowInterceptTouchEvent(true)` 防止斜滑被翻页抢走；
4. `ACTION_UP` 才真正 `seekTo(目标时间)`；松手或取消都清 armed、隐藏提示。

单击呼出控制条由 `GestureDetector.onSingleTapConfirmed` 负责——只在"没发生滚动"时触发，与拖动天然不冲突。ViewPager2 是竖向容器，只拦截竖直拖动，横向拖动本就完整传给视频画面，所以"左右滑即调时间"实现很顺。

关键代码（`SeekHelper.bind()`）：
```kotlin
private val touchSlop = ViewConfiguration.get(b.root.context).scaledTouchSlop

private fun arm(e: MotionEvent) {
    val p = PlayerPool.player ?: return
    if (p.duration <= 0) return
    armed = true
    startMs = p.currentPosition          // 进入 armed 的瞬间才取时间
    startX = e.rawX
    msPerPx = p.duration.coerceAtMost(180_000L).toFloat() / b.root.width.coerceAtLeast(1)
    b.playerView.parent?.requestDisallowInterceptTouchEvent(true)
    showHint(startMs)
}

fun bind() {
    b.playerView.setOnTouchListener { v, e ->
        gesture.onTouchEvent(e)            // 给 GestureDetector 处理单击
        when (e.actionMasked) {
            ACTION_DOWN -> { decided=false; armed=false; downX=e.rawX; downY=e.rawY }
            ACTION_MOVE -> {
                if (!decided) {
                    val dx = abs(e.rawX - downX); val dy = abs(e.rawY - downY)
                    if (dx >= touchSlop || dy >= touchSlop) {
                        decided = true
                        if (dx >= dy) arm(e)      // 水平 ≥ 竖直 → seek；否则放行翻页
                    }
                }
                if (armed) { v.parent?.requestDisallowInterceptTouchEvent(true); showHint(targetOf(e,...)) }
            }
            ACTION_UP, ACTION_CANCEL -> {
                if (armed && e.actionMasked == ACTION_UP) PlayerPool.player?.seekTo(targetOf(e,...))
                armed = false; b.seekHint.visibility = View.GONE
            }
        }
        true   // 全量消费，事件不外泄
    }
}
```

注意：快速斜向滑动会被判定为调时间（以先超阈值的方向为准），想翻页请尽量竖直滑；若实测误触偏多，把阈值从 `scaledTouchSlop` 加大到固定 16dp 即可。

---

## 5. 构建与发布流程（必须照做）

**中文路径是坑**：工作区 `e:\AI\AI编程-网站转APK` 含中文，Kotlin 编译 worker 会把路径转成乱码找不到源文件。必须复制到 ASCII 路径编译。

```powershell
# 0. 先在工作区改好 app/build.gradle.kts 的 versionCode / versionName，再同步

$env:JAVA_HOME = "C:\Users\Administrator\.cache\jdk17\jdk-17.0.21.1+2"
$src = "E:\AI\pektino-reel-work\pektino-reel"
$dst = "C:\Users\Administrator\.cache\pektino-build"

# 1. 增量同步工作区 → ASCII 构建目录（/E 不删 dst 独有文件，保留 .gradle/build 缓存）
robocopy $src $dst /E /NFL /NDL /NJH /NJS /XD .git .gradle build
# robocopy 退出码 0~7 都算成功（1=有文件复制，3=复制+删除均发生）；≥8 才是真错误
if ($LASTEXITCODE -le 7) { "SYNC OK" } else { "SYNC FAILED: $LASTEXITCODE" }

# 2. 编译 debug 包（debug 签名可直接安装；无需 --offline，依赖已在全局 gradle 缓存）
Set-Location $dst
& "C:\Users\Administrator\.trae-cn\tools\gradle\latest\bin\gradle.bat" assembleDebug --console=plain 2>&1 `
  | Select-String "BUILD SUCCESSFUL|BUILD FAILED|^e: |error:"

# 3. 拷回工作区，按版本命名（产物固定是 app-debug.apk）
Copy-Item "$dst\app\build\outputs\apk\debug\app-debug.apk" "$src\pektino-reel-v2.9-arm64.apk" -Force
```

编译期注意：
- 沙箱环境下 Kotlin compile daemon 常会报 `AccessDeniedException: kotlin-daemon-client-tsmarker*.tmp` / `Could not connect to Kotlin compile daemon`——这是沙箱限制，**Gradle 会自动回退进程内编译**，只要最终输出含 `BUILD SUCCESSFUL` 即为成功（v2.9 实测 56s 通过）。
- 产物是 `app-debug.apk`（debug 签名，可直接 `adb install` 安装），不是 `app-arm64-v8a-debug.apk`；`abiFilters` 只影响打包的 so，不改变产物文件名。
- v3.7 起 `assembleRelease` 可用：R8 收缩（7.47MB→1.83MB）；签名规则 = 根目录 `keystore.properties`（storeFile/storePassword/keyAlias/keyPassword，**路径必须用正斜杠**）存在则正式签名，否则回退 debug 签名（可覆盖安装旧版）。正式 keystore 在 `E:\AI\pektino-reel-work\signing\pektino-release.keystore`（仓库外备份，密钥不入仓库）；注意 debug↔release 签名互不覆盖安装，切换需卸载重装（本地收藏/历史清空）

环境位置：
- JDK17（Temurin）：`C:\Users\Administrator\.cache\jdk17\jdk-17.0.21.1+2`
- Gradle 8.13：`C:\Users\Administrator\.trae-cn\tools\gradle\latest\bin\gradle.bat`；**v3.7 起仓库自带 gradlew wrapper**（8.13），本地/CI 均可用 `./gradlew`
- AndroidSDK：`C:\AndroidSDK`（platforms 21/30/37.0，licenses 已接受）
- 镜像构建目录：`C:\Users\Administrator\.cache\pektino-build`（settings/build/gradle.properties 与工作区一致，`.gradle`/build 缓存保留，增量编译快）

---

## 6. 版本历史

| 版本 | 内容 |
|---|---|
| v1 (6.99MB) | WebView + JS 注入抓地址方案——已废弃（预载不可控、不稳定） |
| v2 | 纯原生重构：SiteApi flight 解析 + PlayerPool + 双形态 UI + 5 页签 |
| v2.1 | insets 状态栏修复 |
| v2.2 | surface 挂载重构 + 线路设置弹窗（当时误判为网络问题） |
| v2.3 | **403 修复**：移除 Referer（用户实测确认有效）+ 403 换桌面 UA 重试 + 两阶段新鲜直链（移植油猴脚本逻辑）+ 错误信息按状态码映射 |
| v2.4 | TextureView 修画面错位；竖屏状态栏/横屏沉浸；页签 adapter 复用 + 预加载与 UI 隔离 + 全回调兜底（修每周/每月/所有时间空白与切回每日消失） |
| v2.5 | surface 交接彻底重构：PlayerPool 单一 attachedView 持有者 + attach 强制 `player=null→player` 全新连接（修 TextureView 复用后变换残留仍"左侧一条"）+ ReelSurface 诊断日志；applyBars 改为 root.post 后执行 + requestApplyInsets + SHORT_EDGES 刘海模式（修沉浸不生效）；页签 post 块加 currentTab/mode 守卫（修快速切换时旧 post 在新页签上执行导致状态错乱）；reelIndex 移入 TabState 按页签隔离（修切回每日位置串台）；收藏页签 refreshFavTab 本地同步（修 end=true 卡死导致新增收藏后空白）；loadTab 成功清 lastError；loadingView 按页签状态显隐；SiteApi 列表层接入 ProxySettings + refreshNetwork()；PlayerActivity settled 标志拦截 onPageSelected(0) 初始误播 |
| v2.6 | 播放页/沉浸模式竖滑（pager.orientation=VERTICAL，此前从未设置过默认横滑）；resize_mode 改 fit（修横屏视频被 zoom 裁切拉高看不出是横屏）；**顺滑播放策略重构**：playAt 立即用预载源秒开（旧方案先等详情页解析是卡顿主因）+ 后台解析新鲜直链 + 失败(403/404)自动换源无缝重试 + 404 清过期缓存重新解析；启动并行预取 4 页签首页（多线程，切页签秒出内容）；GRID 切页签 replace 后 scrollToPosition(0)（此前 scrollToPosition 在 replace 前无效导致"位置串台"）；toggleFav 无条件 refreshFavTab + 页签显示"收藏(n)"；UI 美化：圆角卡片(bg_card+clipToOutline)、胶囊页签(bg_tab_active)、沉浸页底部渐变(bg_reel_gradient)、播放页顶部渐变、时长徽章(bg_badge)、顶栏按钮圆角(bg_chip) |
| v2.7 | **自定义 Media3 控制层** view_player_controls.xml（controller_layout_id）：中区完全留空，底部条 `[播放/暂停][时间][下载][进度条]`，Media3 约定 ID（exo_play_pause/exo_position/exo_duration/exo_progress）自动绑定；**长按+水平拖动 seek 手势**（ReelAdapter.SeekHelper：基于当前时间相对偏移 msPerPx=min(时长,180s)/屏宽，实时 seekHint 预览，松手 seekTo，requestDisallowInterceptTouchEvent 防 ViewPager2 抢事件）；底部信息区移除大心形、infoText 长按复制；顶栏收藏按钮固定 32dp 仅变色（白→粉）；**下载功能**：控制栏「下载」按钮 → VideoDownloader 单例后台线程（切页/退出不影响）→ API29+ MediaStore.Downloads RELATIVE_PATH="Download/pektino" 免权限 / API26-28 公共目录+WRITE_EXTERNAL_STORAGE(maxSdk=28) 运行时申请；优先 resolveFreshUrl 真直链；文件名 `作者_视频ID_时间戳.mp4`；新增「下载」页签（DL_TAB=5）：DownloadStore JSON 持久化（直链/信息/文件名/时间），支持复制直链/复制信息/播放本地文件（VideoEntry.toMediaItem 对 content:/file:/绝对路径绕过 rewrite）/删除记录+文件；MainActivity 修复 ReelAdapter onFav→onDownload 签名冲突 |
| v2.8 | 控制层改**两行**：第一行整行进度条（exo_progress match_parent），第二行 `[播放/暂停][当前时间/总时长][下载]`，解决信息文字与控件挤压；**彻底删除**播放页底部信息文字（item_reel.xml 移除渐变容器与 infoText，ReelAdapter 删除绑定；顶栏已有 account/时长/收藏数，信息不丢失）；页签去掉「收藏(n)」数字（删除 updateFavTabTitle）并改为 **HorizontalScrollView 横向滚动** + 页签 padding 28→16，修 6 页签溢出导致的竖排文字 |
| v2.9 | **控制条显隐去掉内置动画**（PlayerView 加 `app:animation_enabled="false"`，两行整层同一帧显/隐，修复"进度条先消失第二行后消失"的视觉时间差）；**seek 手势改左右滑直接触发**（删除长按逻辑：ACTION_DOWN 记录起点，首次移动超过 ViewConfiguration.scaledTouchSlop（系统默认约8dp）时判定方向，dx≥dy 即进入 armed（此刻取 currentPosition 为 startMs），竖直更大放行 ViewPager2 翻页；armed 中 requestDisallowInterceptTouchEvent + 实时 seekHint，松手 seekTo）；**预载激进策略**：TargetPreloadStatusControl 改为 dist in 1..10 各预载前 10s（PRELOAD_FORWARD_COUNT=10，删除 ±2→2s 规则，-1 仍 3s）；**缓存 512MB→1024MB LRU** |
| v3.0 | **缓存键改 dbId**：`VideoEntry.toMediaItem()` 对网络视频 `setCustomCacheKey("v${dbId}")`（本地文件不设键，避免串槽），修复"同一视频 twimg URL 变体不同 → 默认按完整 URL 当键 → 各存一份 → 退出重进重新下载"；`PlayerPool.onPlayerError` 的 404 分支增加 `cache.removeResource("v${dbId}")` 清掉坏缓存，保证换源重试不会命中旧数据。注意：改键后旧的 URL 键缓存成为孤儿（只能等 LRU 淘汰或手动清一次） |
| v3.1 | **缓存命中可视诊断**：playAtInternal 开播时 `cache.getCachedBytes("v{dbId}", 0, 1GB)` + Toast 显示「本视频已缓存 XMB / 未缓存」（Log tag `ReelCache`），用于排查用户报告"退出重进同视频仍走网络"。源码链路已核实：Media3 1.11.1 `ProgressiveMediaPeriod.buildDataSpec()` L1388 `.setKey(customCacheKey)`，键会传入缓存层；两次抓取 pektino 首页 twimg URL 逐字符稳定（?tag 不变）。待用户用 Toast 结果定性：显示"已缓存"但用户仍见流量 → 流量来自 v2.9 激进预载（每次开列表预载 10 条×10s）；显示"未缓存" → 查"退出清缓存"开关是否误开或写入路径 |
| v3.2 | **强诊断版**：用户实测 v3.1 报告"第二次开播显示已缓存，但只有前几秒的量，后面仍走网络"。新增三个诊断点：①开播 Toast「已缓存 X（库内 N 条）」；②PlayerListener.onPlaybackStateChanged==ENDED 时 Toast「播完:本视频缓存共 Y」+Log（对比 Y 与文件大小可定性写入是否完整）；③OkHttp 拦截器 Log 每次上游请求的 URL+Range 头（暴露真实走网络的字节区间）。注意：Media3 1.11.1 Cache 接口**没有** getContentLength 方法（编译踩过）。判读表：播完Y≈文件大小 且 重进开播X≈Y → 缓存完好流量来自预载；Y≈文件 但 X≪Y → SimpleCache 索引持久化丢失；Y 本身几 MB → 写入未完成（查加载器 Range 日志） |
| v3.3 | ★**双层 CacheDataSource 修复（缓存不增长根因）**：源码实证 `DefaultPreloadManager.Builder` 同时 setCache + setDataSourceFactory(自带cache的factory) 时，其内部 `DefaultMediaSourceFactorySupplier.get()` 会再包一层 CacheDataSource 并 **`setCacheWriteDataSinkFactory(null)` 硬编码禁写**；播放部分命中时外层读命中 span 持锁，内层（我们的、写使能）`startReadWriteNonBlocking` 返回 null → 走 `openNextSource` 的 "data is locked → bypass" 分支 → **纯读网络不写缓存**（cds.java openNextSource L710-735 实证）→ 长视频"已缓存 35MB 恒定、观看网速几 MB/s 但缓存不增长"。修复：builder 只 setDataSourceFactory(我们的 CacheDataSource.Factory)，**删除 builder.setCache(cache)**——单层缓存（读+写），预载写入走 PreloadMediaSource 加载路径（不再用 PreCacheHelper，功能等价）。新增 Cache.Listener（onSpanAdded 累计）监听本次播放真实写入量，播完 Toast 显示「缓存共 Y，本次新增 Z」。编译坑：Cache.Listener 第三方法是 **onSpanTouched(cache, oldSpan, newSpan)**，不是 onSpanUpdated |
| v3.4 | **实验版（v3.3 无效后）**：用户实测 v3.3 长视频仍"开播已缓存 35MB、播完新增 0"→ 双层理论被推翻，写入完全未发生。SimpleCache 源码实证锁语义：`startReadWriteNonBlocking` 中读命中 span **不持锁**（touchSpan），仅 lockRange 失败（range 被并发锁）才返回 null → bypass 不写。最大嫌疑：**预载加载器**（PreloadMediaSource 预载完成后 MediaPeriod 保留、lockRange 持续到移交/取消，与播放器并发锁同一 key）。v3.4 改动：①PRELOAD_FORWARD_COUNT 10→0（彻底关预载，排除锁源）；②OkHttp EventListener 按 URL 前缀统计"当前播放视频"真实网络字节；③播完 Toast 增加网络读取量对比「缓存共 Y，新增 Z，网络读取 W」。判读：关预载后新增>0 → 锁源=预载（需设计共存：预载完成即释放/预载仅限未播放条目）；仍新增=0 且 网络读取>0 → 锁源另有其人（下一步日志落盘 /sdcard/Android/data/*/files 抓 upstream Range 序列）。注意：诊断期间下滑不再秒开（预载关闭） |
| v3.5 | ★**真相大白 + 正式版**：v3.4 用户实测长视频「缓存 35MB（与其电脑下载的全文件大小一致）、新增 0、网络读取 0、网速安静」→ **缓存机制自 v3.0（dbId 键）起一直完全正常**！历史上误导观测的来源：①"网速几 MB/s + 缓存增长"= v2.9 激进预载（10条×10s）的后台流量；②"新增 0"= 全命中时的正确结果；③"进度条逐步显现"= ExoPlayer **内存缓冲**从磁盘缓存按需填充（领先播放位置约 50s），与磁盘缓存命中与否无关。缓存语义（已向用户讲清）：按字节区间存储，"看到哪缓存到哪"；跳看则跳过区间未缓存，下次播放"本地有的读缓存、没有的现场下载并补写"。v3.5 = 恢复 PRELOAD_FORWARD_COUNT=10（用户确认选 C）+ 移除全部诊断代码（Toast/Cache.Listener/OkHttp EventListener/upstream Range 日志/watch* 字段），保留 v3.3 的单层 CacheDataSource 结构（builder 只 setDataSourceFactory）与 v3.0 的 dbId 缓存键。结论性教训：排查缓存问题先区分"内存缓冲进度条"与"磁盘缓存"，以及预载流量与播放流量的观测混淆 |
| v3.6 | **退出播放回到正在观看的视频**（用户需求）：此前退出全屏播放后瀑布流仍停在当初点击的位置，若播放中已竖滑到别的视频、或 MainActivity 被系统回收重建（播放时内存压力大很常见），回来就"不在原处"甚至直接回顶。实现：① PlayerActivity 新增静态 `lastEntry`，翻页时持续记录正在观看的条目（利用生命周期顺序 MainActivity.onResume 先于 PlayerActivity.onDestroy，退出前必已写好）；② MainActivity.onResume 读取 lastEntry 后立即清空，按 dbId 在当前页签 items 中定位，找到则 `scrollToPositionWithOffset` 精确恢复（同时同步 reelIndex，沉浸模式也定位到同一视频）；数据未到位时由 renderTab 兜底重试，数据到尽头仍找不到（收藏被取消/刷新）才回顶；③ 补齐 `onSaveInstanceState`/恢复：页签、形态、网格首可见位置、reelIndex，修 Activity 被回收重建后"每日页签 + 顶端"的问题；手动切页签作废未完成的恢复。注意：GRID→REEL→退出链路中 mode 未持久化保存前次值，onResume 只在 GRID 形态恢复滚动位置，沉浸形态位置由 TabState.reelIndex 既有机制保证 |
| v3.7 | **观看历史 + 离线筛选器**（用户需求）：HistoryStore（filesDir/history.json，playAt 挂钩记录，上限 200）+ 历史页签与 SimpleCache 实时交集；筛选器三态：离线（默认，缓存字节 ≥ 时长×100KB/s 估算可断网播）/ 全部 / 仅联网，筛选条在历史页签内部（三个选项点选，仅历史页显示），条目徽标显示已缓存大小或"未缓存·需联网"。同批：freshCache 30min TTL；PlayerActivity 进程死亡兑底；解析器夹具测试（真实 SSR 快照 5 用例）；零结果自诊断文案；R8 收缩（7.47→1.83MB）+ 可选正式签名 + GitHub Actions CI（tag 触发 Release） |
| v3.7.1 | **历史页闪退修复**：tabStates 只开了 6 槽（0-3 榜单/4 收藏/5 下载），HIS_TAB=6 点击即数组越界 → Array(7)；筛选器从顶部页签栏移入历史页内部（用户要求：筛选是历史里的功能） |
| v3.7.2 | **页签切换黑屏修复**：① 沉浸模式切页签返回时 attachCurrentHolder 可能因 ViewHolder 未完成布局取不到 → 黑帧挂屏；改返回 Boolean + post 补挂一拍再 playIfChanged；② renderTab 异常自愈包装：任何渲染异常强制恢复一致网格状态（有内容重铺/无内容可点错误提示），绝不允许半渲染纯黑残局；③ scrollToPosition(0) 延迟到布局完成后执行并加页签守卫（GONE→VISIBLE 同帧滚动竞态） |
| v3.7.3 | **历史页滚动刷新回顶修复**（用户报告"隔几秒刷一下、滑动几下回顶"）：根因=瀑布流"距底 4 条加载下一页"钩子对本地页签也生效，历史 loadTab 分支绕过 end 守卫 → 每次滚动到底都重扫缓存+重建列表+scrollToPosition(0)；修复=onScrolled 对 currentTab >= FAV_TAB 直接 return + refreshHistoryTab 内容无变化（VideoEntry 结构相等）跳过 adapter 重建 |
| v3.8 | **站点新增三页签全移植**（用户需求）：源站导航新增 宝藏发掘(/zh-CN/treasure)、飙升(/zh-CN/trending)、随机(/zh-CN/random)，App 页签栏同步增加，顺序与源站一致（…所有时间 → 宝藏发掘 → 飙升 → 随机 → 收藏/下载/历史）。改动极小：SiteApi.TABS 追加 3 个 Tab（新页 initialItems 结构与既有解析器完全兼容，分页同样 ?page=N，实测 2/3 页均 200）；MainActivity 页签常量 FAV_TAB=7/DL_TAB=8/HIS_TAB=9、tabStates Array(10)，其余逻辑（预取/分页/沉浸模式）全走 TABS 泛化零改动；versionCode 21 / versionName 3.8.0 |
| v3.9.0 | **下载页本地播放闪退修复 + 历史排序 + 页签左右滑 + 预载收敛 + 信息弹窗**（用户反馈合集）：①下载页播放闪退根因=PlayerPool.rankOf() 对未进预载清单的 URL 调 getValue 抛 NoSuchElementException（下载页本地条目从未 addToPlaylist）→ rankOf 改为缺失时同步登记；同时本地 Uri（content://）不能走 OkHttp 上游 → 数据源改为 RoutingDataSource（本地→DefaultDataSource 直读，网络→CacheDataSource），playAt 对本地条目跳过观看历史/新鲜直链/预载管理；②历史页签按观看时间排序：HistoryStore 每条记录持久化 viewedAt，all(ascending) 正/倒序；历史筛选条新增「排序：最新在前/最早在前」切换；③历史页滑动几下回顶根因=沉浸模式 onPageSelected 滑到倒数第2条触发 loadTab(HIS_TAB)→renderTab(keepPosition=false)→reelIndex 归零 → 本地页签不再触发 loadTab、loadTab 的 DL/HIS 分支改 keepPosition=true；④页签内容区左右滑切换页签（OnItemTouchListener，水平位移≥72dp 且 >1.5×竖移，竖向滚动即放弃）；⑤预载策略收敛：仅当前(distance=0)与下一条(+1)各前10s，取消前方10条与上一条预载；⑥播放控制栏「下载」右侧新增「信息」按钮 → 弹窗展示视频名称/上传者/ID/推文/时长/收藏/分辨率/码率/大小（文本可选中，带复制全部）；弹窗打开暂停、关闭自动恢复播放；网络大小来自 OkHttp 响应头 Content-Range/Content-Length 观测（PlayerPool.contentLengths），退而用已缓存字节估算；⑦返回页签偶发回顶根因=Activity 重建/恢复路径上 renderTab 的 scrollToPosition(0) 晚于 scrollToGrid(pos) 的 post 执行，把恢复位置覆盖成 0；修复=存在待恢复状态时不归零、scrollToGrid 目标已可见时不滚动、onResume 在重建恢复中不覆盖 saved 位置、下载页不参与 dbId 恢复；⑧本地构建 keystore.properties 的 storeFile 改相对路径 ../signing/pektino-release.keystore（目录挪位后仍可用）；versionCode 22 / versionName 3.9.0 |

## 7. 遗留事项 / 可优化点

- 预载秒数固定（前方10条各10s / 上1条3s），未做网速自适应；激进预载对流量和缓存压力更大（1024MB LRU 兜底）
- 收藏页签（FAV_TAB）数据来自 FavoriteStore，与站点无同步
- 播放页已实现**左右滑 seek**（见 4.8.2）与单击呼出控制条；尚未实现亮度/音量滑动调节、双击快进

## 8. 踩坑速查（一条一条都是真踩过的）

| 症状 | 根因 | 解法 |
|---|---|---|
| 视频全放不出，封面正常 | 请求带 Referer 被 twimg CDN 拒（403） | 全局禁用 Referer + 403 换 UA 重试 + 新鲜直链 |
| 解析结果为空 | flight 数据 `\"` 转义未先反转义 / 截取起点错 | 见 4.1，先 `\\(.)→$1` 再括号配对 |
| 列表中文顶到状态栏 | 未做 insets 让位 | setOnApplyWindowInsetsListener（见 4.6） |
| 播放页黑屏 | 扫描 childCount 找 surface 不可靠 | activePosition + onViewAttachedToWindow（见 4.4） |
| 画面左侧一条右侧黑 | SurfaceView 在 ViewPager2 复用错位 | `surface_type="texture_view"` |
| TextureView 仍左侧一条（v2.4 后） | attach 同 view 时 Media3 setPlayer 早退跳过，SurfaceTexture 变换矩阵残留；且滑动期间新旧两个 PlayerView 同时绑 player | PlayerPool 单一 attachedView + attach 强制 `pv.player=null→player` 全新连接（见 PlayerPool.attach） |
| 横屏视频在竖屏被拉高看不出是横屏 | item_reel 的 resize_mode="zoom" 是裁切填充 | 改 `resize_mode="fit"`：完整显示、上下留黑边，横屏视频一眼可辨 |
| 播放页/沉浸模式左右滑 | ViewPager2 默认横滑，代码从未设置 orientation | `pager.orientation = ViewPager2.ORIENTATION_VERTICAL`（MainActivity 和 PlayerActivity 都要设） |
| 滑到下一条要等 1-2 秒才播 | playAt 先同步等详情页解析（resolveFreshUrl 网络往返）才开播，放弃预载缓冲 | playAt 立即用预载 MediaSource 秒开 + 后台解析新鲜直链，仅播放失败时 maybeRetryWithFresh 无缝换源（404 先 invalidateFreshUrl 清过期缓存） |
| 切页签要现场等网络加载 | 首次切页签才发请求 | onCreate 时 prefetchAllTabs() 并行预取其余页签首页（各自 thread，st.loading 防重入，失败静默由用户进入时 loadTab 兜底） |
| GRID 切页签"位置串台" | scrollToPosition(0) 在 gridAdapter.replace 之前调用无效 | renderTab GRID 分支 replace 后、!keepPosition 时 scrollToPosition(0) |
| 页签切过去空白 / 切回来内容消失 | 每次重建 ReelAdapter + 回调链异常中断 | adapter 复用 + try/catch 隔离（见 4.5） |
| Kotlin 编译乱码找不到文件 | 工作区中文路径 | 复制到 ASCII 路径编译（见 5） |
| `setMediaSource(mediaSource, true)` 编译错 | getMediaSource 返回可空 | 空值回退 setMediaItem |
| `handleAudioBecomingNoisy` unresolved | 在 ExoPlayer.Builder 上 | 从 player 实例上删除 |
| 退出播放后网格不在原处 / 回顶 | ①返回时 MainActivity.onResume 先于 PlayerActivity.onDestroy，在 onDestroy 里交接拿不到退出时条目；②MainActivity 原先完全无 savedInstanceState 处理，被系统回收重建后必回默认页签+顶部 | 播放页翻页时持续写静态 lastEntry，onResume 读取一次即清；onSaveInstanceState 保存页签/形态/网格首可见位置/reelIndex，onCreate 恢复（见 v3.6） |
