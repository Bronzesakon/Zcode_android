# Web 4.2.0 与「去原生核心薄壳」兼容性审计

- 审计对象：官方远程页 **4.2.0**（`https://zcode.z.ai/remote/v4?app_version=4.2.0`）对本仓壳层注入/桥契约的兼容性
- 被审壳层：`android/app/src/main/assets/inject.js`（1410 行）、`blob-save.js`、`MainActivity.kt`、桥契约（页面→原生 5 个事件；原生→页面 `window.ZCodeShell.postMessage` + 4 个 Blob 方法 + `__zcodeShellDiag`）
- 依据：本机快照 `Reference_web/4.2.0/`（gitignored），对比 `Reference_web/4.0.0/`、`Reference_web/3.17.2/`
- 取证方式：全部结论来自 4.2.0 快照内的 `grep -aob`（byte offset），不引用 4.0.0 或文档推断
- 审计日期：2026-12-09

## 0. 结论摘要

| # | 项 | 4.2.0 状态 | 判定 |
|---|---|---|---|
| 1 | 滚动容器 / 滚动条 CSS / gutter / `--color-border` | 容器与 token 仍在；`::-webkit-scrollbar{width:14px}` 与 3px 药丸**已删除**，改为 `scrollbar-width:thin` | **建议改**（功能不失效，`readPageBarSpec()` 已空转） |
| 2 | 状态栏取色四档（`pageStateName` / `hasZaiTheme` / 主题判定） | 全部判据仍在，四档色值与页面 token 逐一吻合 | 无影响 |
| 3 | 刷新按钮锚点（对话页主题菜单 / 宽屏头部 / 登录页判据） | 锚点与文案仍在；**登录/回调页迁移到 `/remote/v4` 本身**，`isAuthSurface()` 已漏判 | **建议改** |
| 4 | `history.state.zcodeMobilePage` 与返回按钮 `L8` | 路由开关仍在；`history.back()` 分支自 4.0.0 起已删除（→ 页内视图切换 + replaceState） | **建议改**（`canPinChatRoute` 的历史栈守卫已失去必要前提） |
| 5 | `window.zcode?.log` 日志汇 | 仍存在、签名不变（`officeFilePreview` chunk）；新增 `mobile-diagnostic` 结构化出口（可选宿主 sink） | 无影响（附可选建议） |
| 6 | `blob:` 下载 | 仍是 `<a download href=blob:>` + click；无 File System Access | 无影响 |
| 7 | 版本闸门（`Pir`→`hEr`、`remote-version-title`、`location.replace`） | 比较逻辑、`aria-labelledby`、`showModal`、阻断范围均不变 | 无影响 |
| 8 | 新增风险（CSP / SW / 新参数 / 新存储键 / cookie） | 无 CSP meta、无 Service Worker、无必需新参数；新增 1 个可选 sessionStorage 键 | 无影响（响应头 CSP **未能确证**） |
| 9 | 上传 / 下载 / 登录流程 | 仍走 `<input type=file>`；`MODE_SAVE` 从未被请求；回调落在 `/remote/v4`（白名单内） | 无影响（`/web-remote` 前缀已死，属清理项） |

**必须改：0 项。建议改：3 项（1 / 3 / 4）。必须恢复的原生能力：无。**

## 1. 版本指纹

| 文件 | 大小 | SHA-256 |
|---|---|---|
| `assets/index-D5v_E3N1.js` | 7,519,091 B | `ddbe71a16883a2d5a88ab863f12cae9399766f0d5e8a37fd655961b91e3e4f01` |
| `assets/index-Bl67ZX54.css` | 499,402 B | `d542575ad842b3c40ebbb2f4fbcb9142ad3848676c03e499ed67eee80c4c1aad` |
| `index.html` | 18,495 B | `26ce7614ec5c7757b380ca8f8dae61fcd7df221a89bffcf12bb4cf79b163f174` |

- 抓取时间：`2026-12-09T11:48:02.671Z`（`_manifest.json` `fetchedAt`）
- `deploymentVersion = 4.2.0`，`assetPrefix = /remote/v4/4.2.0/`，共 2,583 个文件 / 53,873,952 B
- 对比基线：4.0.0 = `index-FxFL5k5N.js` / `index-CDWX_rwI.css`；3.17.2 = `mobile-index.js`

证据记法：`JS@n` = `assets/index-D5v_E3N1.js` 第 n 字节；`CSS@n` = `assets/index-Bl67ZX54.css`；`HTML@n` = `index.html`；`INTL@n` = `assets/IntlProvider-DIisUyeE.js`；`PREVIEW@n` = `assets/officeFilePreview-B6X55-u3.js`。

## 2. 逐项结论

### 2.1 滚动容器 / 滚动条 / gutter / 颜色 token —— 建议改

| 判据 | 4.0.0 | 4.2.0 | 结论 |
|---|---|---|---|
| `[data-v4-timeline-scroll]` 主对话容器 | 有（4.0.0 JS@4,882,437 附近 `data-v4-timeline-scroll=true`） | **有**：`JS@4,954,959` 属性 `"data-v4-timeline-scroll":"true"`，同时带 `data-testid`、`data-following`、`onScroll` | 仍成立 |
| `::-webkit-scrollbar{width:14px;height:14px}` | 有：`4.0.0 CSS@459,411` | **已删除**（4.2.0 CSS 中 `width:14px` 命中 0 次） | 变了 |
| `::-webkit-scrollbar-thumb{background:var(--color-border); border:3px solid #0000; border-radius:9999px; min-width/min-height:32px}` | 有（4.0.0 CSS@459,4xx） | **已删除**（4.2.0 CSS 中 `::-webkit-scrollbar-thumb` 命中 0 次） | 变了 |
| 新的滚动条声明 | `*{scrollbar-width:auto; scrollbar-color:var(--color-border) transparent}` | `*{scrollbar-width:thin; scrollbar-color:var(--color-border) transparent}`（`CSS@465,804` / `CSS@465,825`） | 变了（标准属性 thin 取代 webkit 伪元素） |
| `scrollbar-gutter` 挂点 | `[scrollbar-gutter:stable_both-edges]` 挂在主时间线容器 | **同**：`JS@4,955,559` 仍是主容器 className 里的 `[scrollbar-gutter:stable_both-edges]` | 未变（3.17.2 是 `stable`，4.0.0 起即 both-edges） |
| `--color-border` 仍是滑块颜色 | 是 | **是**：`:root,:host{--color-border:#0a0a0a1a}`（`CSS@15,973`）、`.dark{--color-border:#fafafa1a}`（`CSS@437,146`），且仍是 `scrollbar-color` 的取值 | 仍成立 |

后果：
- **归零侧仍有效**。页面现在用非 `!important` 的 `*{scrollbar-width:thin}`，我们注入的 `scrollbar-width:none!important` + `::-webkit-scrollbar{width:0}`（`inject.js:798`）依旧全胜，内容盒宽度可回收、`scrollbar-gutter:auto!important` 仍能抵消 `stable both-edges` 的两侧预留。
- **自绘侧「逐像素复刻」失效**。`readPageBarSpec()`（`inject.js:877`）只认 `::-webkit-scrollbar` 的宽度/内缩/最短值；4.2.0 里这些规则一条都不剩（现存 `::-webkit-scrollbar` 全是 Radix 的 `display:none`、diff 视图的 `width:0`、以及页面自己的嵌入隐藏脚本 `JS@3,004,389`，`pxOf()` 全部返回 0 被跳过），于是永远吃 `BAR_FALLBACK{rail:14, inset:3, min:32}` ⇒ 我们画的是「14px 轨道 + 8px 药丸」，而页面现在的 `thin` 条约 11–12px、无内缩。视觉上滑块偏细偏内，与页面自身观感不再一致；诊断串里的「8px/28 物理像素」也随之失真。
- 真机测量基准要改：以前「占宽 14」是页面声明，现在是引擎的 thin 宽度，归零后仍应为 0（`scrollbarReport()` 判据本身不用改）。

最小改法（只动注入层，不动原生色表）：
1. `inject.js:877 readPageBarSpec()`：`::-webkit-scrollbar` 一条都读不到时，按 `scrollbar-width:thin` 的语义兜底 —— `rail ≈ 11…12`、`inset = 0…2`、`min` 取页面旧值 32 或直接不要最小高；或改为读 `getComputedStyle(scroller).scrollbarColor` 决定颜色（颜色路径已可用，不必改）。
2. `inject.js:824-838` 与 `MainActivity.kt:280-291` 的注释同步改写（引用的是已消失的 14px 规则）。
3. `barReportGeometry()` 的期望值文案从「8px」改为「thin 宽度」。

### 2.2 状态栏取色四档 —— 无影响

| 判据 | 4.2.0 取证 | 结论 |
|---|---|---|
| `.zcode-boot-loading` 启动壳 | `HTML@9,025`（#root 内预渲染壳，class 与样式均在 `index.html`）；**主包对它引用 0 次**（React 用 `createRoot(#root)` 首帧整体替换子节点，壳仍会消失，`JS@7,489,524`） | 仍成立（判据是「壳在不在」；页面不再按 class 名清理，不影响我们） |
| `theme-zai-light` / `theme-zai-dark`（`hasZaiTheme`） | 仍在，且仍由**顶层 IIFE 在 `createRoot` 之前**切换：`JS@138,624`（`Ku`/theme sync）、`JS@7,489,401`（紧接 `createRoot` 之前） | 仍成立 |
| 主题判定 `data-zcode-browser-theme-surface` | `HTML` 内联 bootstrap `syncBrowserThemeSurface()` 仍写该属性 + `style.colorScheme`；主包常量 `JS@137,231` 同名字符串 | 仍成立（另新增 `data-zcode-bootstrap-theme` 与 `html.dark` 类，不影响我们） |
| `.bg-header`（窄屏对话页标题栏） | `JS@5,618,575`：`section[data-mobile-page=chat]` 的 `h-11 … bg-header` 头行 | 仍成立 |
| `.bg-sidebar` / `[data-workspace-sidebar-panel]` | `CSS@130,766`（Tailwind 工具类）；`JS@6,538,327`（面板 data 属性）、`JS@6,538,796`（`bg-sidebar`） | 仍成立 |
| `.bg-background-win-alt`（宽屏外框 / 设置页左列） | `CSS@116,821` 定义、`JS@4,740,083` 使用；主题取值 `CSS@457,771` = `#2b2b2b`（`#ececee` 在同段 light 主题） | 仍成立 |
| 窄/宽判据 | 页面断点常量 `JS@3,653,748` = `(max-width: 767px) and (hover: none) and (pointer: coarse)`，与 `inject.js:383 NARROW_QUERY` 逐字相同 | 仍成立 |

四档色值与页面 token 逐一核对（结论：无需改 `PageBarColor.kt`）：
- `boot-shell #fafafa/#171717` = `:root`/`.dark` 的 `--color-background`（`CSS@14,507` / `CSS@435,739`）。4.2.0 首帧 html 已带 `dark` 类 ⇒ 首帧背景直接就是 `.dark` 值 `#171717`，与 boot-shell 的暗色**恰好相同**（机制变了，颜色没变）。
- `boot #f8f8f8/#161616` = 页面主题作用域的 `--color-background`（`CSS@450,114` / `CSS@457,771`）。
- `main-surface #ececee/#2b2b2b` = `--color-background-win-alt`（`CSS@457,771`）。
- `main-header #ffffff/#202020` = 主题作用域 `--color-header`（`CSS@450,880` = `#fff`，`CSS@458,535` = `#202020`）。

### 2.3 刷新按钮锚点 —— 建议改（仅登录页判据）

| 判据 | 4.2.0 取证 | 结论 |
|---|---|---|
| 手机头部主题菜单 = `button[aria-haspopup="menu"]` | `JS@5,615,793` `U1n()`：`VS`=DropdownMenu / `HS`=asChild Trigger，`aria-label = webRemoteControl.themeMenu.trigger`；`JS@5,618,953` 作为 chat 头行第三个子节点渲染 | 仍成立（Radix 运行时写 `aria-haspopup="menu"`，页面源码仍无字面量） |
| `looksLikeThemeLabel` 文案 | 中文 `选择主题`（`INTL@187,885`）；英文 `Choose theme`（`INTL@733,750`）；日 `テーマを選択`、韩 `테마 선택` | 仍成立（`选择主题` 精确命中；`Choose theme` 含 `theme`）。注：英文「Switch theme」→「Choose theme」的变化发生在 4.0.0 之前，4.2.0 与 4.0.0 一致 |
| 宽屏锚点 `header[data-testid="workspace-header"]` | `JS@5,638,813`：`<header data-testid="workspace-header" data-workspace-header-variant=… class="@container/workspace-header … h-12">` | 仍成立 |
| 宽屏「最后一个菜单按钮」 | 头部内的帮助菜单 `workspace-help-menu-trigger`（常量 `JS@1,076,593`，渲染 `JS@5,421,159`）仍是 DropdownMenuTrigger（`HS`/`US`）⇒ 运行时 `aria-haspopup="menu"` | 仍成立 |
| 兜底 testid | `side-pane-toggle` `JS@1,070,085`、`terminal-toggle` `JS@1,070,063` | 仍成立 |
| 登录 / 授权页判据 | **变了**：4.2.0 把「登录回调页」搬到了 `/remote/v4` 本身 —— `iEr()`（`JS@7,449,850`）= pathname 为 `/remote/v4` 或 `/remote/v4/` 且带 `state` 且带 `code|authCode|error`；`tDr()`（`JS@7,490,038`）另含 `/share/callback`、`/cn/share/callback`；页面标题 `ZCode - Web Remote Control Sign In`；成功后 `location.replace(e ?? '/remote/v4')`（`JS@7,490,440`） | **失效**：`inject.js:1191 isAuthSurface()` 只认 `bigmodel.cn` / `chat.z.ai/auth*` / `zcode.z.ai` 的 `/web-remote|/share|/cn/share`，对 `/remote/v4?state=&code=` 返回 false |

后果与风险：登录页没有菜单按钮（`JS@7,390,053` `Pwr()` 只有 `main.bg-background > section.bg-card` + 重试按钮），也没有 `workspace-header` / `side-pane-toggle`，所以 `refreshAnchor()` 仍返回 null ⇒ **不会真的注入**，只是那条「找不到锚点」的 debug 日志会在登录页出现。「登录页绝不注入」这条不变量从「结构性保证」退化为「靠锚点不存在而偶然成立」。另外 `MainActivity` 的桥仍会挂在这类 URL 上（`/remote` 前缀命中），`pinChatRoute` 也可能把 `zcodeMobilePage:'chat'` 写进回调 URL（页面在该路径下不看它，无害）。

最小改法：`inject.js:1191` 增加一条 —— host 为 `zcode.z.ai` 且 pathname ∈ `{'/remote/v4','/remote/v4/'}` 且 `search` 含 `state` 且含 `code|authCode|error` ⇒ 视为 auth 面（与 `iEr()` 同判据，纯 URL 判断，不碰 Cookie）。同处删掉已成死分支的 `/web-remote` 前缀。

### 2.4 `zcodeMobilePage` 与返回按钮 `L8` —— 建议改

| 判据 | 3.17.2 | 4.0.0 / 4.2.0 |
|---|---|---|
| `history.state.zcodeMobilePage` 仍是路由开关 | 有 | **有**：`a8(e,t)`（`JS@5,616,619`）= `'zcodeMobilePage' in e && e.zcodeMobilePage === t`；`X1n()` 用它定初始视图；`Y1n()` 用它补写 state；`popstate` 用它回读 |
| 返回按钮走 `history.back()`（`L8(history.state)`） | 有：`3.17.2/mobile-index.js@5,264,267` | **已不存在**：`history.back` 在 4.0.0、4.2.0 主包中命中 **0** 次 |
| 现在的返回 | — | `JS@5,617,516`：`w = () => { v('home'); a8(history.state,'chat') && history.replaceState({...state, zcodeMobilePage:'home'}) }` —— 纯视图切换 + replaceState，不回退历史 |
| 页面自己也会钉 chat state | — | `Y1n()`（`JS@5,616,888`）：窄屏进入 chat 视图时 `replaceState/pushState` 补 `zcodeMobilePage:'chat'` |

后果：
- `pinChatRoute()` 仍必要（重载后 `X1n()` 靠 state 回到对话页），**仍成立**。
- `canPinChatRoute()`（`inject.js:257`，「`history.length > 1` 才钉」）的原始理由——「钉了之后返回按钮会走 `history.back()` 而无处可回」——**已经不成立**：返回不再是历史回退。于是当前行为多了一个副作用：闸门 `location.replace` 后的新文档若 `history.length === 1`，我们放弃重钉并焚掉标记，用户被送回首页（少了原可保留的上下文）。
- 反过来说，**放宽守卫不会再有「用户被钉死在对话页」的风险**。

最小改法：`inject.js:257-263` 让 `canPinChatRoute()` 恒真（或仅在「页面不是窄屏对话视图」时不钉），并把 `inject.js:245-256` 的注释更新为 4.2.0 语义；`inject.js:265-285` 的分支保留但不再需要「无历史条目」分支。

### 2.5 `window.zcode?.log` 日志汇 —— 无影响

- 仍存在：`PREVIEW@710` `window.zcode?.log?.(t,n)`、`PREVIEW@791`、`PREVIEW@1,152`（`let e=window.zcode?.log; e && e('info',[i])`）。签名 **`(level, args[])`** 与我们的 sink 完全一致。
- 该 chunk 在 4.2.0 的 `index.html` 里是 `modulepreload`（每次都加载），所以日志通路不受懒加载影响；4.0.0 用的是同一个 chunk（`officeFilePreview-DD4AXcDa.js`），**写法未变**。
- 新增（可选）：主包还会向一个**可选宿主 sink** `T?.({zcode_type:'mobile-diagnostic', …})` 发结构化诊断（`JS@7,501,547`、`JS@7,501,995`，字段含 event/state/pairStatus/closeCode/visibilityState）。它不经过 `window.zcode`（主包对 `window.zcode` 引用 0 次），我们没有提供该 sink ⇒ 这些事件被静默丢弃。`T` 的来源未能确证（疑似桌面宿主注入的回调），故**不建议**现在去猜着实现；若要补，先确证 `T` 的注入点再动。

### 2.6 `blob:` 下载 —— 无影响

三处下载路径与 4.0.0 逐处对应，仍是「`URL.createObjectURL` + `<a download>` + `click()`」：
- `JS@2,545,868`（文件下载；若宿主提供 `saveFile` 则走 `t({data, suggestedName})`，否则回落到 blob 锚点）
- `JS@3,211,781`（markdown 表格导出 CSV，`download='table.csv'`）
- `JS@7,364,209`（`fwr()` 兜底保存：`n.href=t; n.download=o; n.click()`）
- `showSaveFilePicker` / `showOpenFilePicker` / File System Access：**命中 0 次**；也没有新的 RPC 取代它。

⇒ `blob-save.js` 的「捕获 `<a download href^="blob:">` 点击」仍然是唯一需要的钩子；`MainActivity` 的 `DownloadListener` 兜底同理。

### 2.7 版本闸门 —— 无影响

| 判据 | 4.2.0 取证 |
|---|---|
| `desktopAppVersion` 与 URL `app_version` 比较 | `JS@7,457,896`（`check()` 读 `a.desktopAppVersion?.trim()`）、`JS@7,458,005`：`pathname.replace(/\/+$/,'') === '/remote/v4'` 且 `searchParams.get('app_version') !== s` ⇒ 写回 `app_version` 并置阻断 URL |
| 未就绪 → `location.replace` | `JS@7,501,088` `navigate: e => window.location.replace(e)` |
| 已就绪 → 阻断 modal | `JS@7,486,886` `YEr()`：`document.createElement('dialog')` + `aria-labelledby="remote-version-title"` + `aria-describedby="remote-version-description"`；`JS@7,487,800` 调用 `showModal()`（⇒ `[open]` 存在）；中文标题「桌面版本已更新」（`JS@7,486,886` 段内 `r?…`） |
| 阻断范围 | `isBlocked()` 调用点 17 处，与 4.0.0 完全相同（4.0.0 也是 17）；另加 `keydown` 捕获期 `stopImmediatePropagation`（`JS@7,501,178`），4.0.0 已有同款 |

⇒ `inject.js:578 versionGateBlocked()` 的 `dialog[aria-labelledby="remote-version-title"][open]` 判据**仍精确**；`versiongate` 事件的语义（阻断时不要重载）不变。

### 2.8 新增风险（CSP / SW / 参数 / 存储键 / cookie） —— 无影响（一项未确证）

- **CSP**：`index.html` 中 `http-equiv` / `Content-Security-Policy` 命中 **0**；页面自身仍用**内联 `<script>` 与 `<style>`**（启动主题 bootstrap、boot 壳样式），一个会拦内联的 CSP 会先把页面自己打断 ⇒ 我们注入 `<style>` 与内联脚本被拦的概率极低。响应头级 CSP **未能确证**：抓取工具只记录 `content-type` / `last-modified`（`Reference_web/tools/fetch-snapshot.mjs:96`），未记录安全头。
- **Service Worker**：4.2.0 全部 `.js` 中 `serviceWorker` 命中 **0**；`index.html` 也无注册 ⇒ 不存在「SW 抢先接管导致注入时机偏移」的风险。
- **新增 URL 参数**：仅 `embedded=app`（`JS@3,001,123`、`JS@3,001,379`），且只用于 coding-plan 支付回调判定，**非必需**。`app_version` 仍是闸门必需的（我们本来就带着）。
- **新增存储键**：`zcode:web-remote-control:bootstrap-shell`（sessionStorage，`index.html` 内联脚本读取后**立即 remove**，只影响首帧底色，可选）；另有 `zcode-theme`、`zcode:coding-plan:embedded`、`zcode-locale-preference`（后者 `JS@3,077,639`，我们 `refreshButtonLabel()` 读的就是它，仍有效）。**没有**任何「必须由宿主预置」的键。
- **跨域 / cookie**：仍为同源 bootstrap + relay，未发现新的请求头或凭证要求；cookie 仍由 `CookieManager` 覆盖（`MainActivity` 未改）。
- 备注（非契约）：`index.html` 现预载约 60 个模块（`IntlProvider` 单文件 6.4 MB），冷启动更重；只影响首屏时长与看门狗预算，不影响注入契约。

### 2.9 上传 / 下载 / 登录流程 —— 无影响

- 上传仍走 `WebChromeClient.onShowFileChooser`（页面侧仍是 `<input type="file">`；`showOpenFilePicker` 命中 0）。`accept` 的唯一字面量是截图入口 `accept:"image/*"`（`JS@2,041,392`）；主输入框的 accept 由变量构造、无静态字面量，但 `UploadMime.normalisePlatform()` 同时兼容通配 MIME / 具体 MIME / 点号扩展名三种形态，与页面写法无关 ⇒ 无需改。
- `MODE_SAVE`：页面从不请求（无 `showSaveFilePicker`），`MainActivity.kt:481` 的「返回 false」仍是死分支但安全。新的宿主 `saveFile` 钩子（`JS@2,545,868` 分支）我们没提供 ⇒ 自动回落到 blob 锚点，符合预期。
- 登录回调：`/remote/v4`（`JS@7,490,440`）仍在白名单 `https://*.z.ai/remote*` 内（`RemoteUrl.isAllowed` 只要求 path 以 `/remote` 开头）；`chat.z.ai` / `bigmodel.cn` 授权页仍留在 WebView（`isTrustedNavigation`）⇒ 不变。
- 清理项（不阻断）：`RemoteUrl.AuthSurface.ZCODE` 注释与 `authSurfaceOf()` 里的 `/web-remote` 前缀在本版已无对应页面（回调迁到 `/remote/v4`），保留无害。

## 3. 必须改清单

**无。** 4.2.0 没有让任何一条桥契约、注入点或原生能力失效的改动。

若后续要把 2.3 的「登录页不注入」重新做成结构性保证（而不是靠锚点恰好不存在），那一项可升级为必须改 —— 但它今天不会造成可见故障。

## 4. 建议改清单（按收益排序）

| # | 改什么 | 涉及文件 | 最小改法 |
|---|---|---|---|
| S1 | 自绘滚动条规格源已失效（`readPageBarSpec()` 永远吃 fallback 14/3/32，与 `thin` 不符） | `android/app/src/main/assets/inject.js`（`:824-838` 注释、`:877-934` 规格读取、`:996-1015` 几何诊断） | 读不到任何 `::-webkit-scrollbar` 宽度时按 `thin` 语义兜底（rail≈11–12 / inset 0–2 / 不强制 32 最短）；诊断串期望值同步 |
| S2 | 登录/回调页判据漏判（`/remote/v4?state=&code=`） | `android/app/src/main/assets/inject.js:1186-1212 isAuthSurface()` | 追加「`zcode.z.ai` + pathname ∈ {`/remote/v4`,`/remote/v4/`} + 含 `state` + 含 `code|authCode|error`」；删 `/web-remote` 死分支 |
| S3 | `canPinChatRoute` 的历史栈守卫失去前提，反而丢掉一次可恢复的会话 | `android/app/src/main/assets/inject.js:245-285` | 守卫改恒真（或按视图判断），更新注释为「4.2.0 返回=视图切换，无 history.back」 |
| S4（可选） | 页面新增 `mobile-diagnostic` 结构化诊断出口未接 | 待定（需先确证 sink `T` 注入点） | 先取证再实现；不要凭猜写桥方法 |

顺带清理（零风险、纯注释）：`MainActivity.kt:280-291` 与 `inject.js:754-801` 引用的 `::-webkit-scrollbar{width:14px}` 已不存在。

## 5. 未能确证项

1. **响应头级 CSP**：抓取工具不记录安全响应头；`index.html` 无 meta CSP。若线上真有 `script-src` 白名单且允许 `'unsafe-inline'`，我们无影响；若禁止 inline，页面自己的启动脚本先挂 ⇒ 逻辑上不可能，但仍无法给出 header 证据。
2. **`mobile-diagnostic` 的宿主 sink `T` 来源**：`T` 在该 hook 内由调用方注入，主包内未见 `window.zcode` 引用；无法确证它是否就是留给原生壳的第二个出口。
3. **主 composer 上传框的 `accept` 具体值**：仅 1 处字面量（`image/*`），其余由变量拼装，静态不可见；因 `UploadMime` 与 accept 形态无关，不影响结论。
4. **登录页是否会随视口渲染菜单按钮**：以当前代码（`Pwr()` 无菜单类组件）推断不会；未在真机验证。
5. **`thin` 滚动条在目标 WebView 的实际像素宽**（按 Chromium 规范约 11–12 CSS px，未实机测量）；S1 的兜底值需真机复核一次。

## 6. 证据索引（byte offset）

| 主题 | 位置 |
|---|---|
| 主对话滚动容器 `data-v4-timeline-scroll="true"` | `JS@4,954,959` |
| 时间线容器 class `[scrollbar-gutter:stable_both-edges]` | `JS@4,955,559` |
| `*{scrollbar-width:thin}` / `scrollbar-color:var(--color-border) transparent` | `CSS@465,804` / `CSS@465,825` |
| `width:14px`（4.2.0 消失 / 4.0.0 存在） | 4.2.0: 0 次；4.0.0 `CSS@459,411` |
| `--color-border` 定义 | `CSS@15,973`（:root）、`CSS@437,146`（.dark） |
| `--color-background` 定义 | `CSS@14,507`（neutral-50）、`CSS@435,739`（.dark neutral-900）、`CSS@450,114`（#f8f8f8）、`CSS@457,771`（#161616） |
| 启动壳 `zcode-boot-loading` | `HTML@9,025`（主包引用 0 次） |
| `theme-zai-*` 切换（IIFE / 顶层） | `JS@138,624`、`JS@7,489,401` |
| `data-zcode-browser-theme-surface` | `JS@137,231` + `index.html` 内联 `syncBrowserThemeSurface` |
| 窄屏断点 `(max-width: 767px) and (hover: none) and (pointer: coarse)` | `JS@3,653,748` |
| `bg-header`（chat 头行）/ `bg-sidebar` / `data-workspace-sidebar-panel` / `bg-background-win-alt` | `JS@5,618,575` / `CSS@130,766`+`JS@6,538,796` / `JS@6,538,327` / `CSS@116,821`+`JS@4,740,083` |
| 主题菜单按钮 `U1n()`（DropdownMenu）/ 文案 | `JS@5,615,793`、`JS@5,618,953` / `INTL@187,885`（选择主题）、`INTL@733,750`（Choose theme） |
| `header[data-testid="workspace-header"]` / 帮助菜单 | `JS@5,638,813` / `JS@5,421,159`（常量 `JS@1,076,593`） |
| `side-pane-toggle` / `terminal-toggle` | `JS@1,070,085` / `JS@1,070,063` |
| 登录回调页判据 `iEr()` / 路由 `tDr()` / 回调 `replace('/remote/v4')` | `JS@7,449,850` / `JS@7,490,038` / `JS@7,490,440` |
| `zcodeMobilePage` 判定 `a8` / 补写 `Y1n` / 返回 `w` | `JS@5,616,619` / `JS@5,616,888` / `JS@5,617,516` |
| `history.back`（3.17.2 有 / 4.0.0、4.2.0 无） | 3.17.2 `mobile-index.js@5,264,267`；4.0.0/4.2.0 = 0 |
| `window.zcode?.log` | `PREVIEW@710`、`PREVIEW@791`、`PREVIEW@1,152` |
| `mobile-diagnostic` 出口 | `JS@7,501,547`、`JS@7,501,995` |
| `<a download>` + blob 三处 | `JS@2,545,868`、`JS@3,211,781`、`JS@7,364,209` |
| 版本闸门比较 / navigate / dialog / showModal | `JS@7,457,896`+`JS@7,458,005` / `JS@7,501,088` / `JS@7,486,886` / `JS@7,487,800` |
| 页面自己的嵌入滚动条隐藏脚本 `zcode-coding-plan-hide-scrollbar` | `JS@3,004,151`（样式文本 `JS@3,004,389`） |
| `embedded=app` / `zcode-locale-preference` | `JS@3,001,123` / `JS@3,077,639` |

## 7. 方法说明

- 全部结论在 4.2.0 快照内取证：`grep -aob <token>` 取字节偏移，再以 `tail -c +<offset-Δ> | head -c` 读上下文判定语义；与 4.0.0 / 3.17.2 同法对比后才标「变了」。
- 三条否定结论的取证方式：`width:14px`、`::-webkit-scrollbar-thumb`、`history.back`、`showSaveFilePicker`、`showOpenFilePicker`、`serviceWorker` 在对应文件内命中 0 次（并在 4.0.0 / 3.17.2 中确认其曾经存在，以证明「变了」而不是「一直如此」）。
- 未修改任何源码；未执行 `git add/commit`；未运行 gradle。
