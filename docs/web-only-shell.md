# 去原生核心版（WebView-only 薄壳）

> 本文件描述 `main` 分支当前的形态：壳不再持有任何后端原生核心，前台行为全部交给
> 官方网页自身。原生核心版保留在 `native-core` 分支（副 worktree `.worktrees/native-core`），
> 仅作存档与回归构建，不再发布预发布。

## 一句话

壳 = WebView 宿主 + 六件界面注入 + 三项网页能力补齐 + 诊断日志。没有 relay 连接、
没有任务状态、没有通知、没有前台服务。

## 保留了什么

### 宿主必需
| 项 | 位置 |
|---|---|
| WebView 宿主与 document-start 注入 | `MainActivity.configureWebView` / `installInjection` |
| 首次配对三入口（扫码 / 粘贴 / 手输） | `MainActivity.showSetup` 等 + `res/xml/shortcuts.xml` |
| 链接白名单（https + `*.z.ai` + `/remote`） | `MainActivity.shouldOverrideUrlLoading` + `core/RemoteUrl.kt` |
| edge-to-edge 与状态栏内边距 | `core/WindowInsets.kt` |
| 渲染进程崩溃后完整重建 WebView | `MainActivity.onRenderProcessGone` |

### 界面贴合（注入层）
| 项 | 注入层章节 |
|---|---|
| 状态栏底色跟随页面（状态名 + 主题名 → 查表） | §6 页面状态上报 + `core/PageBarColor.kt` |
| 自绘悬浮滚动条（页面滚动条归零 + 8px 药丸滑块） | §7 |
| 对话页头部刷新按钮（宽屏落工作区头部；登录/授权页不注入） | §8 |
| 版本闸门①：`location.replace()` 后重钉 `history.state` | 启动段 `pinChatRoute` |
| 版本闸门③：探测「桌面版本已更新」阻断 modal | §6 `versionGateBlocked` |

### 网页能力补齐
| 项 | 位置 |
|---|---|
| 上传二选一弹窗（相册 / 文件） | `UploadSourceDialog.kt` + `core/UploadMime.kt` |
| 下载链接交系统 `DownloadManager` | `MainActivity.enqueueDownload` + `core/DownloadPlan.kt` |
| 页面内 Blob「另存为」分块落盘 | `BlobSaveManager.kt` + `core/BlobSavePolicy.kt` + `assets/blob-save.js` |

### 诊断
`core/Diagnostics.kt` + `core/ShellLog.kt`（logcat / 环形缓冲 / 落盘文件三路）、
注入层页面日志汇（`window.zcode.log` → 原生日志）、`core/InjectionReadiness.kt`、
设置页的日志查看 / 分享 / 清空。

## 删除了什么

- **协议与承载**：`NativeRelayClient` / `RelayBridge` / `RelayWire`（原生直连 relay 的全部数据面）
- **任务状态与通知判据**：`TaskStore` / `NotifyState` / `SessionsIndexState` / `ControllerTasksState` /
  `PromotionPolicy` / `PreviewSettle`
- **通知渲染**：`notify/Notifier.kt` / `notify/LiveUpdate.kt` / `notify/CardDismissReceiver.kt`
- **后台生存**：`KeepAliveService.kt` / `DiagReceiver.kt`，以及 WAKE_LOCK、
  FOREGROUND_SERVICE(_SPECIAL_USE)、REQUEST_IGNORE_BATTERY_OPTIMIZATIONS、
  POST_NOTIFICATIONS、POST_PROMOTED_NOTIFICATIONS 六项权限
- **交接与恢复策略**：`CarrierHandback` / `HandoffState` / `HandoffCoverState` /
  `ConversationRecoveryPolicy` / `SurvivalVerdict` / `ProbeLifetime`
- **注入层**：可见性劫持、WebSocket hook、主线程成本仪表、协议客户端接线、心跳与失速恢复、
  通知点击定位、进对话铁判准、卡死体征量具、KICK / degrade 实验、回前台对话恢复、
  后台失速自愈 nudge、向输入框发消息造流、握手失败看门狗；`assets/zcode-protocol.js` 整文件
- **依赖**：`okhttp`

`ShellRuntime.kt` 由 3088 行重写为约 150–200 行：只做桥消息分发（ready / diag / pagelog /
pagestate / versiongate）、页面状态回调、注入就绪位、诊断指令转发。

## 桥接契约

页面 → 原生（`window.ZCodeShell.postMessage`）只剩 6 种事件：

```
ready          {href, documentId}
diag           {level, message}
pagelog        {level, args[]}
pagestate      {state, theme, documentId}
versiongate    {blocked}
```

原生 → 页面：`postMessage` 与 4 个 Blob 方法（`beginBlobSave` / `appendBlobChunk` /
`finishBlobSave` / `cancelBlobSave`）；诊断入口 `window.__zcodeShellDiag(cmd)`，只支持
`pagestate`（强制上报一次）与 `scrollbar`（打印滚动条几何）。

`config()` 已删除，注入层不再读取任何原生配置。

## 已知行为变化

1. **不再学习 `desktopAppVersion`**。原实现从页面的 `bootstrap-response` 入站帧里读它，
   需要逐帧观测 WebSocket——正是本次删除的对象。后果：桌面端升级版本后，页面会做一次
   `location.replace()` 整页换 URL；壳靠闸门①把 `history.state` 重钉回对话页，闸门③探测
   阻断 modal。
   **补偿**：页面换出来的新 URL 会由 `MainActivity.maybePersistVersionedUrl` 回写进
   `Prefs.remoteUrl`（只接受"仅 `app_version` 不同"的替换，形状判定在
   `core/VersionedUrl.kt`，有 8 条 JVM 单测）。因此整页导航只发生一次，之后每次启动
   直接带正确版本号，不必重新扫码。
2. **没有后台能力**。退后台后网页是否继续工作完全由网页自身与系统决定；壳不再保活、
   不再发通知、不再展示流体云。
3. **诊断指令大幅缩减**，只保留 `pagestate` 与 `scrollbar` 两个页面侧指令。

## 对最新网页（4.2.0）的兼容状态

审计报告：`docs/android/web-4.2.0-shell-compat-audit.md`（快照 `Reference_web/4.2.0/`，本机保存）。

结论：**无必须改项**。注入依赖的锚点全部仍在——`[data-v4-timeline-scroll]`、
`--color-border`、`[data-mobile-page="chat"]`、`window.zcode?.log`、`<a download href="blob:">`、
版本闸门（`desktopAppVersion` + `remote-version-title` modal）；入口无 CSP、无 Service Worker。

随版本调整的三处：

1. **滚动条规格源变了**：4.2.0 删掉 `::-webkit-scrollbar{width:14px}` 与 3px 药丸，改用
   `scrollbar-width:thin + scrollbar-color:var(--color-border)`。注入层读不到页面规格时沿用兜底
   14/3/32 并打一行日志（功能不受影响：归零 CSS 仍生效，滑块颜色仍读 `--color-border`）。
2. **登录回调落在远控入口本身**：`/remote/v4?state=…&code|authCode|error=…` 现在也被判为
   授权页，刷新按钮不注入（旧版 `/web-remote` 判据保留，兼容旧部署）。
3. **路由钉的守卫放宽**：4.0.0 起返回按钮不再走 `history.back()`，`history.length > 1` 的前提
   消失，现改为有 `history` 就钉——否则闸门 `replace()` 后（length===1）会白丢一次会话恢复。

## CI

`on.push.branches: [main, native-core]`：

- `main` → 构建 + 覆盖滚动预发布 `android-pre`（稳定下载链接）
- `native-core` → 只构建，不发布（`prerelease` 任务的 `refs/heads/main` 门挡住）

## 本地构建

```bash
cd android
./gradlew :app:testReleaseUnitTest :app:assembleRelease --console=plain
```

需要 `android/local.properties`（SDK 路径）与 `android/key.properties` + `android/scratch/`
（签名 keystore），三者均被 git 忽略，CI 走 `ANDROID_*` Secrets。
