# 4.0.0 压缩 bundle：文件菜单“另存为…”调用链与失败点审计

- 审计日期：2026-11-27
- 审计性质：只读静态审计；未修改应用代码，未在设备上复现。
- 主目标：`E:\Zcode_android\Reference_web\4.0.0\assets\index-FxFL5k5N.js`
- 主文件大小：7,411,071 字节
- 主文件 SHA-256：`ebe9f36907f2b89319d6057bb02f86f2f1eb3e7c9d7e962ba269ae0728626d0c`（与 `_manifest.md:1194` 一致）
- 相关 chunk：
  - `E:\Zcode_android\Reference_web\4.0.0\assets\pptxElementReference-Ct_RYKky.js`
  - `E:\Zcode_android\Reference_web\4.0.0\assets\src-B6VfM4vn.js`
- source map：目标目录 `assets` 下 `.map` 文件为 0，主 bundle 无 `sourceMappingURL`。本报告只能基于压缩后源码，不能恢复原始文件名/行号。

## 偏移约定

- `offset`：使用 Node 以 UTF-8 读入后的 **0-based JavaScript 字符串索引**。主 bundle 是 ASCII，因此该值等于字节偏移；两个相关 chunk 含 Unicode，不能把字符串索引当作字节偏移。
- `行:列`：1-based，按 `\n` 切分；列是 JavaScript 字符串中的 UTF-16 code unit 序号。
- Kotlin/JS 可读源码直接使用 1-based 行号。

---

## 一、结论先行

1. **`cs()` 不是平台选择器，而是严格的 `usePlatform()`。** 它从 `pptxElementReference-Ct_RYKky.js` 的 React Context 取平台对象；根组件 `_br` 通过 `Fee` Provider 注入路由层传入的 `platform`。
2. **Web 路由确实选择 `fxr`。** “Web + Server”路径调用 `fxr()`；“Web 远程控制”路径调用 `fxr({ externalWebRemoteControlProxy: { requestPlatformMethod: U, ... } })`。两条路径的 `saveFile` 都固定是 `uxr`，与代理是否存在无关。
3. **`externalWebRemoteControlProxy` 是页面自己构造的 Relay 控制面 RPC 包装。** `U` 发送 `platform-request`、等待 `platform-response`；它不是安卓 `ZCodeShell` 提供的方法。响应端实现不在本 web bundle 内。
4. **`fileService.stat/readFileRange` 不是 `requestPlatformMethod`。** 它们是通道名为 `file` 的 ChannelClient RPC：
   - Web + Server：二进制 WebSocket → `BTe` 帧协议 → `VTe` ChannelClient → `mxr.fileService`。
   - Web 远程控制：Relay WebSocket 先开 `workspace-bridge`，随后同一套 ChannelClient 二进制 RPC 通过 `rpc-frame` 数据面到达桌面端。
5. **安卓 WebView 薄壳不能提供这两个文件 RPC。** 壳只暴露 `ZCodeShell.postMessage/config`；注入层观察/转发页面 WebSocket，不实现 `file` 通道，也没有 `platform-request` 处理器。文件读取必须由远端 server/桌面 bridge 回答。
6. **`saveAsFailed` 是点击处理函数 `YRt` 的 catch 默认分支。** 只有错误消息精确等于 `file_too_large` 或 `file_size_unavailable` 时分别显示 TooLarge/Unavailable；其余异常全部落到 `saveAsFailed`。
7. **Blob anchor 被安卓 DownloadListener 丢弃时，`uxr` 仍返回 `{success:true}`。** `uxr` 在 `a.click()` 正常返回后立即置成功，没有下载完成/失败回调。当前安卓壳对 `blob:` 走 `DownloadPlan.of(...) == null`，只记警告并放弃，因此页面会显示“已开始下载”，不会显示 `saveAsFailed`，但文件不会落地。

---

## 二、截图文件菜单的完整调用链

文件树行组件 `O2n` 的上下文菜单在 `index-FxFL5k5N.js:651:253260` 开始；菜单中的“另存为”调用点在 `651:258309`：

```js
!O && (0,$.jsx)(oz,{
  variant:`context`,
  disabled:k,
  path:t.path,
  workspacePath:f,
  workspaceIdentity:p,
  workspaceRemoteSessionId:m
})
```

后续链路：

```text
O2n 文件树右键菜单
  → oz                      index:359:9680
  → YRt                     index:359:9977
      → cs()                平台 Context
      → kO(...)             工作区服务选择
      → qRt(fileService,...)
          → KRt(...)        stat + 分段 readFileRange + 二次 stat
          → platform.saveFile(...)
              → uxr         Blob + anchor + click
      → JRt(...)            成功/取消后的提示
```

### 2.1 `oz`：可用性门槛

`index-FxFL5k5N.js:359:9680`：

```js
function oz(e){
  let t=$f(),n=cs(),{intl:r}=Y(),i=e.variant===`context`?JR:WC;
  return !t||!n.saveFile
    ? (0,$.jsxs)(i,{disabled:!0,title:r.formatMessage({id:`fileActions.saveAsUnavailable`}),children:[...]})
    : (0,$.jsx)(YRt,{...e})
}
```

- `$f()` 是 Service Context 的可空读取，定义在 `index:240:3687`。
- `cs()` 是严格平台读取；Provider 缺失会在**渲染阶段**抛错，不进入点击 catch。
- 无 Service Context 或平台无 `saveFile` 时，菜单项只是 disabled，不产生 `saveAsFailed`。

### 2.2 `YRt`：点击处理与提示映射

`index-FxFL5k5N.js:359:9977`：

```js
function YRt(e){
  let t=cs(),{intl:n}=Y(),
      {fileService:r}=kO(e.workspacePath,e.workspaceRemoteSessionId,e.workspaceIdentity),
      i=(0,Q.useRef)(!1),[a,o]=(0,Q.useState)(!1),
      s=e.variant===`context`?JR:WC,
      c=async()=>{
        if(!(i.current||!t.saveFile)){
          i.current=!0,o(!0);
          try{
            let i=JRt(await qRt(r,e.path,t.saveFile.bind(t)),t.canOpenLocalFiles);
            i&&Es(n.formatMessage({id:i}))
          }catch(t){
            J.warn(`[FileSaveAs] 保存文件副本失败`,{path:e.path,error:String(t)});
            let r=t instanceof Error?t.message:``;
            Es(n.formatMessage({id:
              r===`file_too_large`?`fileActions.saveAsTooLarge`:
              r===`file_size_unavailable`?`fileActions.saveAsUnavailable`:
              `fileActions.saveAsFailed`
            }))
          }finally{i.current=!1,o(!1)}
        }
      };
  return (0,$.jsxs)(s,{disabled:e.disabled||a,onSelect:()=>void c(),children:[...]})
}
```

`fileActions.saveAsFailed` 的第一次出现位于 `index:359:10583`。

### 2.3 `qRt`：读取完成后调用平台保存

`index-FxFL5k5N.js:359:9409`：

```js
async function qRt(e,t,n){
  let r=await n({data:await KRt(e,t),suggestedName:Wc(t)||`download`});
  if(!r.success&&!r.canceled)throw Error(r.error||`save_failed`);
  return r
}
```

要点：

- `KRt` 先完整读取文件，之后才调用 `saveFile`。
- 保存返回 `{success:false,canceled:true}` 时不抛错，`JRt` 返回 `null`，不提示失败。
- 保存返回 `{success:false,canceled:false}` 时，抛出 `r.error || save_failed`。
- 本链始终传 `data`，所以 `uxr` 的 `e.data ?? await lxr(e.sourceUrl)` **不会进入 `lxr` 网络下载分支**。

### 2.4 `KRt`：读取、校验、防文件变化

`index-FxFL5k5N.js:359:8841`：

```js
var GRt=1024*1024;
async function KRt(e,t){
  let n=await e.stat({path:t});
  if(n.type!==`file`)throw Error(`not_a_file`);
  if(!Number.isSafeInteger(n.size)||n.size<0)throw Error(`file_size_unavailable`);
  let r=n.size;
  if(r>52428800)throw Error(`file_too_large`);
  let i=new Uint8Array(r),a=0;
  for(;a<r;){
    let n=Math.min(GRt,r-a),
        o=await e.readFileRange({path:t,offset:a,length:n});
    if(o.byteLength===0||o.byteLength>n)throw Error(`file_changed`);
    i.set(o,a),a+=o.byteLength
  }
  let o=await e.stat({path:t});
  if(o.type!==`file`||o.size!==r||n.mtimeMs!==o.mtimeMs)throw Error(`file_changed`);
  return i.buffer
}
```

- 单文件上限：50 MiB（`52,428,800` 字节），恰好等于上限可通过。
- 每次最多读取 1 MiB。
- 读取后再次 `stat`，检查类型、大小、`mtimeMs` 是否变化。
- 空文件可读取并返回零长度 `ArrayBuffer`，随后仍会走 Blob anchor。

### 2.5 `JRt`：成功提示

`index-FxFL5k5N.js:359:9576`：

```js
function JRt(e,t){return !e.success||e.canceled?null:t?`fileActions.saved`:`fileActions.downloadStarted`}
```

`fxr` 把 `canOpenLocalFiles` 固定为 `false`，所以 Web 平台保存成功时提示 `fileActions.downloadStarted`，不是“已保存到某个路径”。

---

## 三、`cs()`、`fxr` 与 `externalWebRemoteControlProxy`

### 3.1 `cs` 的真实身份

入口 bundle 顶部导入位于 `index:2:4372`：

```js
import{Q as cs,...,X as Fee,...,Z as hs,...}
from"./pptxElementReference-Ct_RYKky.js";
```

对应 chunk 定义：

- `pptxElementReference-Ct_RYKky.js:1:508`：`g=(0,m.createContext)(null)`
- `:1:536`：`function _({platform:e,children:t}) { ... g.Provider,value:e ... }`
- `:1:621`：`function v(){let e=y();if(!e)throw Error(\`usePlatform 必须在 PlatformProvider 内使用\`);return e}`
- `:1:711`：`function y(){return(0,m.useContext)(g)}`
- `:60:644` 导出映射：`v as Q`、`_ as X`、`y as Z`

因此：

- `cs` = 严格 `usePlatform`。
- `hs` = 可空 `useContext`，不抛错。
- `Fee` = PlatformProvider。

### 3.2 根组件把路由层平台对象放入 Context

`index-FxFL5k5N.js:763:163443`：

```js
function _br(e){
  return (0,$.jsx)(wte,{...children:(0,$.jsx)(Zf,{
    services:e.services,
    ...
    children:(0,$.jsx)(Fee,{platform:e.platform,children:...})
  })...})
}
```

- `Zf` 定义在 `index:240:3338`，把 `services` 放入 `Yf.Provider`。
- `Fee` 把 `e.platform` 放入平台 Context。
- 所以 `cs()` 返回的就是路由层传给 `_br` 的那个对象；它本身不做 Web/桌面/安卓判断。

### 3.3 `fxr` 的平台对象

`index-FxFL5k5N.js:763:206833`：

```js
function fxr(e){
  let t=e?.externalWebRemoteControlProxy;
  return {
    canSelectFilePath:!1,
    canOpenLocalFiles:!1,
    saveFile:uxr,
    selectDirectory:()=>Promise.resolve(null),
    ...
    createTempTextAttachment:e=>t
      ? t.requestPlatformMethod(`createTempTextAttachment`,e)
      : Promise.reject(Error(`Temporary text attachments require a desktop host`)),
    ...
    isDockerAvailable:()=>t?t.requestPlatformMethod(`isDockerAvailable`):Promise.resolve(!1),
    ...
  }
}
```

关键点：

- `saveFile` **永远直接绑定 `uxr`**。
- `externalWebRemoteControlProxy` 只影响 `createTempTextAttachment`、Docker/WSL/MCP 等平台方法。
- `canOpenLocalFiles:false` 决定 Web 保存成功提示为“开始下载”。

### 3.4 路由如何选择 `fxr`

入口 `mwr` 位于 `index:763:351357`：

```js
if(DSr(window.location.pathname)){await twr();return}
if(owr()){await Y9.start();return}
let t;try{t=await awr()}catch(e){...}
try{
  let e=await gxr(t.wsUrl,{onClose:()=>{}}),n=fxr();
  ...
  K9.render(...(0,$.jsx)(_br,{services:e,platform:n,...})...)
}
```

| 路径 | 判定/入口 | 平台对象 | 服务来源 |
|---|---|---|---|
| 会话分享 | `DSr(path)` → `twr` | 不走本文件菜单链 | 独立分享客户端 |
| Web 远程控制 | `owr()` → `Y9.start()` → `pwr` | `fxr({externalWebRemoteControlProxy:{requestPlatformMethod:U,...}})` | Relay + workspace bridge |
| Web + Server | `awr()` → `gxr(wsUrl)` | `fxr()` | 直接 WebSocket ChannelClient |

证据：

- `owr`：`index:763:331494`，匹配 `/remote/v4` 或 `/remote/v4/4.0.0/`。
- `Y9` 的 `connect` 调 `pwr(e)`：`index:763:330536`。
- Web + Server 的 `n=fxr()`：`index:763:351830`。
- 远程控制两处代理注入：`index:763:347131`、`index:763:349234`。

### 3.5 `U` 与 `externalWebRemoteControlProxy` 的来源

`pwr` 位于 `index:763:338931`。它创建 Relay WebSocket 客户端：

- `new WSr({relayWsUrl:uwr(),...})`：`index:763:342117`
- `uwr()`：`index:763:338673`，基于当前页面 origin 计算 Relay 地址。
- `WSr.connect()` 真正建线：`index:763:276918`，`new this.WebSocketCtor(r.toString())`。

`U` 位于 `index:763:344092`：

```js
U=async(e,t)=>{
  let n=await ne(()=>{
    let n=Z9(`platform`);
    return H(
      {zcode_type:`platform-request`,requestId:n,method:e,args:t},
      t=>t.zcode_type===`platform-response`&&t.requestId===n&&t.method===e
    )
  });
  if(!n.success)throw Error(n.error);
  return n.result
}
```

- `H` 是 `ISr(...).requestAppPayload`，属于 Relay 控制面请求/响应。
- 页面把这个 `U` 包装成 `externalWebRemoteControlProxy.requestPlatformMethod`。
- 本 bundle 只有 `platform-request` 的发送方和 `platform-response` 的匹配方；**最终处理平台方法的桌面端/服务端实现不在此 bundle**。
- 安卓壳的 `ZCodeShell` 不参与这条调用。

---

## 四、`fileService.stat/readFileRange` 的真实传输

### 4.1 工作区服务选择

`YRt` 调用：

```js
kO(e.workspacePath,e.workspaceRemoteSessionId,e.workspaceIdentity)
```

- `kO`：`index:334:21031`，直接返回 `OO(...).services`。
- `OO`：`index:334:20264`，根据 workspace、remoteSessionId、identity 选择 base/session 服务。
- `Vrt`：`index:334:19412`：
  - 有 resolved remote session：取 `sessionsById[id].services`；
  - 远程目标但 session 未就绪：取拒绝服务的 Proxy；
  - 否则取 `baseServices`。
- 远程未就绪 Proxy 的错误码是 `ZCODE_REMOTE_WORKSPACE_DISCONNECTED`，定义在 `index:240:14424`；任何文件方法调用都会 reject。
- 根组件通过 `gge(e)` 注册 base services：`index:763:171352`。

### 4.2 通道名 `file`

- `Pit=AO(Ya.File)`：`index:334:30297`。
- `AO(e){return{channelName:e}}`：`index:334:21526`。
- `Ya` 是从 `src-B6VfM4vn.js` 导入的 `vr`；该 chunk `:3:1736` 明确包含 `vr={File:\`file\`,...}`。

因此文件服务通道名是字符串 **`file`**。

### 4.3 动态服务 Proxy

`F_.toService` 位于 `index:289:1962`：

```js
function n(e,t){
  return new Proxy({},{
    get(n,r,i){
      return typeof r==`symbol`?Reflect.get(n,r,i):
        typeof r==`string`
          ? r===`then`?void 0:
            L_(r)?t=>e.listen(r,t):
            I_(r)?e.listen(r):
            async(...n)=>{
              let i=t?.context===void 0?n:[t.context,...n];
              return e.call(r,i)
            }
          : Reflect.get(n,r,i)
    }
  })
}
```

所以：

```js
fileService.stat({path}) 
  → channel.call("stat", [{path}])

fileService.readFileRange({path,offset,length})
  → channel.call("readFileRange", [{path,offset,length}])
```

它们不是本地函数，也不是 `requestPlatformMethod`。

### 4.4 `mxr` 构造文件服务

`mxr` 类位于 `index:763:211685`；构造函数中的关键语句在 `index:763:213194`：

```js
this.fileService=F_.toService(e.getChannel(Pit.channelName))
```

`e` 是 ChannelClient。文件方法最终进入 `VTe.requestPromise`。

### 4.5 Web + Server：直接二进制 WebSocket RPC

1. `awr`：`index:763:331030`，根据 `remote` 参数生成 `/ws/remote/<id>` 或 `/ws`。
2. `gxr`：`index:763:218132`，`new WebSocket(e)`。
3. `hxr`：`index:763:217695`，设置 `binaryType="arraybuffer"`，收发 `Uint8Array`。
4. `BTe`：`index:287:39725`，把 SocketProtocol 的二进制消息切成 RPC 帧。
5. `VTe`：`index:287:41068`，实现 ChannelClient。
6. `VTe.getChannel("file")` 返回 `call/listen`；`call` 进入 `requestPromise`。
7. `requestPromise`：`index:287:41487`，请求类型 `M_.Promise=100`。
8. `sendRequest`：`index:289:76`，序列化 `[请求类型, requestId, channelName, method]` 和参数。
9. 响应类型 `PromiseSuccess/PromiseError/PromiseErrorObj` 分别 resolve/reject；错误消息、name、stack、code 等会被还原。

这是 **WebSocket 上的二进制 RPC**。

### 4.6 Web 远程控制：Relay 上的同一套 RPC

- `W` 在 `index:763:345152` 发送 `workspace-bridge-open`，等待 `workspace-bridge-ready`。
- `Dxr`：`index:763:230036`，返回 `Exr`。
- `Exr`：`index:763:222573`，实现 `protocol={onMessage,send,drain}`，使用 `rpc-frame/rpc-frame-ack`。
- `hCr`：`index:763:299373`，调用 `_xr(e.relayProtocol.protocol, ...)`。
- `_xr`：`index:763:218581`，仍创建 `VTe + mxr`。
- `gCr`：`index:763:300246`，远程 bridge 注册为 session services。

所以远程控制模式下，`stat/readFileRange` 仍是 ChannelClient RPC，只是物理承载变成：

```text
页面 → Relay WebSocket 控制面开桥
     → Relay rpc-frame 数据面
     → 桌面端 workspace bridge
     → file 通道
```

它没有走 `externalWebRemoteControlProxy.requestPlatformMethod`。

### 4.7 与 `requestPlatformMethod` 的边界

对主 bundle 的 `requestPlatformMethod` 做完整字面检索，共 10 处：

- 8 处在 `fxr` 平台对象内部；
- 2 处是远程控制路由把 `U` 注入 `externalWebRemoteControlProxy`。

没有任何一处在 `mxr.fileService`、`F_.toService`、`VTe` 或 `KRt` 内。两条通道是分开的：

| 能力 | 协议 | 用途 |
|---|---|---|
| `fileService.stat/readFileRange` | ChannelClient RPC，channel=`file` | 读取远端工作区文件 |
| `externalWebRemoteControlProxy.requestPlatformMethod` | Relay `platform-request/response` | 桌面平台方法 |

### 4.8 RPC 失败/挂起边界

- `VTe.requestPromise` 没有显式请求超时；只有 cancellation、响应和 `dispose`。
- `sendRequest` 的 `try{this.protocol.send(...)}catch{}` 会吞掉同步发送异常。
- 当连接关闭路径调用 `VTe.dispose` 时，会用 `ConnectionClosed` reject 所有 pending 请求；静态源码未证明每一种关闭都会自动走到该调用。
- 因此，如果传输既不返回也不触发 dispose，点击可能一直保持 busy，**不会立即落 `saveAsFailed`**。是否出现这种挂起取决于实际传输/桌面端，本静态审计未验证。

---

## 五、安卓 WebView 薄壳能否提供这些能力

### 5.1 `ZCodeShell` 的完整公开面

`E:\Zcode_android\android\app\src\main\java\com\zcode\remote\WebAppBridge.kt`：

- 类注释 `:9-18` 明确：页面只能调用 `window.ZCodeShell`。
- `@JavascriptInterface` 只有两个：
  - `postMessage(json)`：`:22-25`
  - `config()`：`:41-76`

没有：

- `requestPlatformMethod`
- `stat`
- `readFileRange`
- 文件通道初始化
- 下载结果回调

`MainActivity.setBridgeAttached` 在 `MainActivity.kt:719-728` 只挂载/摘除这个桥。

### 5.2 注入层不实现平台/文件 RPC

`E:\Zcode_android\android\app\src\main\assets\inject.js`：

- `:423-518` 包装 WebSocket，但 `wrappedSend` 最后仍调用 `originalSend.apply(this, arguments)`；这是观测，不替换协议实现。
- `:1039-1040` 明确“只读壳契约：注入层永不主动开桥”。
- `:1248-1257` 入站只做 `acceptObservedPayload` 被动观察。
- 对 `platform-request`、`platform-response`、`requestPlatformMethod` 的检索为 0。

原生 `NativeRelayClient/RelayBridge` 自己有后台 Relay bridge，用于承载/通知；它是另一条原生连接，不是页面 `fileService` 的服务提供者。

### 5.3 结论

**当前安卓 WebView 薄壳不能提供 `fileService.stat/readFileRange`，也不能提供 `externalWebRemoteControlProxy` 的平台方法。**

页面能工作的前提是：

- Web + Server：页面自己的 `/ws` ChannelClient 能连到 server；或
- Web 远程控制：页面自己的 Relay 连接能开 workspace bridge，桌面端能响应 `file` RPC。

壳只负责加载网页、观察 Relay、维持后台通知承载。若远端 bridge 未就绪，`kO` 可能返回拒绝 Proxy，文件调用会 reject，最终进入 `YRt` 的失败提示。

---

## 六、哪些异常会落 `fileActions.saveAsFailed`

### 6.1 文件菜单 `YRt` 的完整映射

| 阶段 | 条件 | 抛出/返回 | 最终 UI |
|---|---|---|---|
| 菜单渲染 | 无 Service Context 或平台无 `saveFile` | disabled | 不调用，不失败 |
| 首次 `stat` | RPC reject（断线、权限、文件不存在、服务未就绪等） | 原始错误 | 默认 `saveAsFailed` |
| 首次 `stat` | `type !== "file"` | `not_a_file` | `saveAsFailed` |
| 首次 `stat` | size 非安全整数或负数 | `file_size_unavailable` | `saveAsUnavailable` |
| 首次 `stat` | size > 50 MiB | `file_too_large` | `saveAsTooLarge` |
| 分段读取 | 任一 `readFileRange` reject | 原始错误 | 默认 `saveAsFailed` |
| 分段读取 | 返回长度 0 或大于请求长度 | `file_changed` | `saveAsFailed` |
| 分段读取 | 返回值类型异常导致 `i.set` 抛错 | TypeError 等 | `saveAsFailed` |
| 二次 `stat` | RPC reject | 原始错误 | 默认 `saveAsFailed` |
| 二次 `stat` | 类型/大小/`mtimeMs` 与首次不一致 | `file_changed` | `saveAsFailed` |
| `saveFile` | 同步抛错或 Promise reject | 原始错误 | 默认 `saveAsFailed` |
| `saveFile` | 返回 `success:false` 且未取消 | `error || save_failed` | 默认 `saveAsFailed` |
| `saveFile` | 返回 `error:"file_too_large"` | `file_too_large` | `saveAsTooLarge` |
| `saveFile` | 返回 `error:"file_size_unavailable"` | `file_size_unavailable` | `saveAsUnavailable` |
| `saveFile` | 返回 `null/undefined` 等畸形结果 | TypeError | `saveAsFailed` |
| 成功提示 | `JRt`/`formatMessage`/`Es` 在 try 内抛错 | 原始错误 | `saveAsFailed` |
| 用户取消 | `success:false,canceled:true` | 不抛错 | 无提示 |
| 保存成功 | `success:true` | `JRt` | `downloadStarted`（Web） |

注意：`YRt` 只检查**错误消息字符串**，不检查错误类型。任何层只要抛出消息精确为 `file_too_large` 或 `file_size_unavailable`，都会命中对应特殊提示。

### 6.2 `uxr` 自己会吞掉哪些异常

`uxr` 位于 `index:763:206099`，完整函数：

```js
async function uxr(e){
  let t,n,r=!1;
  try{
    let i=e.data??await lxr(e.sourceUrl);
    if(i.byteLength>F9)throw Error(`file_too_large`);
    let a=e.suggestedName.split(/[\\/]/).pop()||`download`,
        o=Array.from(a,e=>e.charCodeAt(0)<32||`<>:"|?*`.includes(e)?`_`:e).join(``).trim()||`download`;
    return t=URL.createObjectURL(new Blob([i],{type:`application/octet-stream`})),
      n=document.createElement(`a`),
      n.href=t,n.download=o,
      document.body.appendChild(n),
      n.click(),
      r=!0,
      {success:!0}
  }catch(e){
    return {success:!1,error:e instanceof Error&&e.message===`file_too_large`?`file_too_large`:`save_failed`}
  }finally{
    if(n?.remove(),t){let e=t;r?setTimeout(()=>URL.revokeObjectURL(e),cxr):URL.revokeObjectURL(e)}
  }
}
```

在 `try` 内可被转成 `{success:false}` 的情况：

- `i.byteLength > 50 MiB` → `file_too_large`。
- `e.suggestedName` 缺失或非字符串 → `save_failed`。
- `Blob` 构造、`URL.createObjectURL` 失败 → `save_failed`。
- `document.createElement`、`appendChild`、`a.click()` 同步抛错 → `save_failed`。
- 其他同步异常 → `save_failed`。

`finally` 里的 `n.remove()` 或 `URL.revokeObjectURL()` 若同步抛错，会逃出 `uxr` 的 catch 并使 Promise reject；随后仍由 `qRt/YRt` 映射为失败。正常浏览器实现下这不是预期路径。

本文件菜单链始终提供 `data`，所以 `lxr` 的协议校验、fetch、HTTP 状态、content-length、超时等失败**不会**参与本次“另存为”链。

### 6.3 另一个 `saveAsFailed`：工作流产物副本

第二次出现在 `index:359:20883`，函数 `szt` 始于 `index:359:20274`：

```js
if(e.byteLength>52428800)throw Error(`file_too_large`);
let r=await n.saveFile({data:Uint8Array.from(e).buffer,suggestedName:t});
if(!r.success&&!r.canceled)throw Error(r.error||`save_failed`);
...
catch(e){
  Es(i.formatMessage({id:
    e instanceof Error&&e.message===`file_too_large`
      ? `fileActions.saveAsTooLarge`
      : `fileActions.saveAsFailed`
  }))
}
```

差异：

- 它直接使用传入的 `platform.saveFile`，不经过 `cs/kO/KRt`。
- 只把 `file_too_large` 特殊映射为 TooLarge。
- 即使平台返回 `file_size_unavailable`，这里也会落通用 `saveAsFailed`。
- 取消仍不提示失败。

---

## 七、Blob anchor 与安卓 DownloadListener 的“假成功”

### 7.1 JS 同步异常与下载后丢弃是两回事

`uxr` 的顺序是：

```text
创建 Blob/object URL/anchor
→ appendChild
→ a.click()
→ r=true
→ return {success:true}
→ finally remove anchor，40 秒后 revoke object URL
```

因此：

| 情况 | `uxr` 结果 | 上层结果 |
|---|---|---|
| `click()` 之前或 `click()` 内同步抛错 | `{success:false,error:...}` | `qRt` 抛错 → `YRt` 失败提示 |
| `click()` 正常返回，但浏览器/WebView 静默不下载 | `{success:true}` | `downloadStarted` |
| `click()` 正常返回，原生 DownloadListener 随后拒绝/丢弃 | `{success:true}` | `downloadStarted` |
| 下载已开始，之后网络/磁盘失败 | `{success:true}` | `downloadStarted`；JS 无失败通道 |

`uxr` 没有：

- `download` 事件监听；
- DownloadListener 回调桥；
- 下载完成 Promise；
- 文件路径或 content-length 回执。

### 7.2 当前安卓壳对 `blob:` 的处理

`MainActivity.kt:561-563`：

```kotlin
webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
    enqueueDownload(url, userAgent, contentDisposition, mimeType)
}
```

`MainActivity.kt:579-582`：

```kotlin
val plan = DownloadPlan.of(url, contentDisposition, mimeType)
if (plan == null) {
    Diagnostics.log("warn", "下载：非 http(s) 链接（无重放地址），不交给下载器")
    return
}
```

`DownloadPlan.kt:49-56`：

```kotlin
/**
 * 只有 http(s) 能交给系统下载器：`blob:` / `data:` 是没有可重放地址的页面内对象，
 * 交给 `DownloadManager` 只会得到一个空文件。返回 null 时调用方应记一行日志并放弃。
 */
fun of(...): Plan? {
    ...
    val scheme = trimmed.substringBefore(':', "").lowercase(Locale.US)
    if (scheme != "http" && scheme != "https") return null
    ...
}
```

现有单测 `DownloadPlanTest.kt:20-28` 明确把 `blob:https://zcode.z.ai/1234-5678` 列为必须拒绝的 URL。

Android 官方 API 也说明 `DownloadListener.onDownloadStart(...)` 的返回类型是 `void`，其职责只是“Notify the host application that a file should be downloaded”，没有向 JS 回传成功/失败的契约：

- <https://developer.android.com/reference/android/webkit/DownloadListener>
- 访问日期：2026-11-27

因此，**如果 blob 下载进入当前 DownloadListener**，原生层会丢弃且无法通知 `uxr`；`uxr` 仍已完成 `{success:true}` 返回。

### 7.3 `MODE_SAVE` 不是本链失败点

`MainActivity.kt:539-544` 对 `WebChromeClient.FileChooserParams.MODE_SAVE` 返回 `false`，记录“暂未实现”。但 `uxr` 没有创建文件 input，也没有调用 `showSaveFilePicker`；它只创建 `<a download>` 并 `click()`。所以不能把 `MODE_SAVE` 未实现当作这条 Blob anchor 链的失败原因。

### 7.4 最终判定

- **DownloadListener 拒绝 blob ≠ JS 同步异常。**
- 当前代码下，blob 被丢弃时不会触发 `fileActions.saveAsFailed`，而是显示 `fileActions.downloadStarted`。
- 这条链的“成功”只表示 **anchor click 调用已发出**，不表示文件已写入磁盘。
- `cxr=4e4`，object URL 在 click 后 40 秒撤销；anchor 在 finally 中立即移除。源码没有等待任何下载完成信号。

---

## 八、故障定位口径

### 如果界面显示 `saveAsFailed`

失败发生在 **anchor click 正常返回之前**，应优先查：

1. `fileService.stat/readFileRange` 的 ChannelClient/RPC 是否 reject；
2. 文件类型、大小、二次 stat 校验；
3. Blob/object URL/DOM API 的同步异常；
4. `saveFile` 返回 `success:false`；
5. 传输挂起时则可能根本不显示失败，而是一直 busy。

原生 DownloadListener 对 blob 的后续丢弃**不能解释 `saveAsFailed`**。

### 如果界面显示“已开始下载”但没有文件

与当前实现一致：

1. `uxr` 已返回 `{success:true}`；
2. 安卓 DownloadListener 收到 `blob:`；
3. `DownloadPlan.of` 返回 null；
4. 原生只记警告并放弃；
5. JS 没有回调，因此不知道下载被丢弃。

建议的根治方向（本审计未实施）：让原生显式接收 blob 字节并写入文件，同时提供下载结果回调；或让 Web 平台保存走一个可回传结果的宿主 RPC，而不是把 `a.click()` 当成完成。

---

## 九、证据索引

### 主 bundle

| 事实 | 位置 |
|---|---|
| 文件树菜单调用 `oz` | `index-FxFL5k5N.js:651:258309` |
| `oz` | `:359:9680` |
| `YRt` | `:359:9977` |
| `saveAsFailed`（文件菜单） | `:359:10583` |
| `KRt` | `:359:8841` |
| `qRt` | `:359:9409` |
| `JRt` | `:359:9576` |
| `szt` / 第二个 `saveAsFailed` | `:359:20274` / `:359:20883` |
| `lxr` / `uxr` / `fxr` | `:763:205314` / `:763:206099` / `:763:206833` |
| `_br` Provider 注入 | `:763:163443` |
| `mwr` 路由分叉 | `:763:351357` |
| `pwr` 远程控制会话 | `:763:338931` |
| Relay 实际 WebSocket 建线 | `:763:276918` |
| `platform-request` 的 `U` | `:763:344092` |
| 两处 `externalWebRemoteControlProxy` 注入 | `:763:347131` / `:763:349234` |
| `workspace-bridge-open` | `:763:345152` |
| `Exr` Relay RPC 数据面 | `:763:222573` |
| `hCr` / `gCr` | `:763:299373` / `:763:300246` |
| `OO` / `kO` / 远程拒绝 Proxy | `:334:20264` / `:334:21031` / `:334:19190` |
| `Pit` / `AO` | `:334:30297` / `:334:21526` |
| `mxr.fileService` | `:763:213194` |
| `BTe` / `VTe` | `:287:39725` / `:287:41068` |
| `F_.toService` | `:289:1962` |
| `hxr` / `gxr` / `_xr` | `:763:217695` / `:763:218132` / `:763:218581` |

### 相关 chunk

| 事实 | 位置 |
|---|---|
| 平台 Context / Provider / 严格 usePlatform / 可空 useContext | `pptxElementReference-Ct_RYKky.js:1:508` / `:1:536` / `:1:621` / `:1:711` |
| `Q=cs`、`X=Fee`、`Z=hs` 导出映射 | `pptxElementReference-Ct_RYKky.js:60:644` |
| `File:\`file\`` 通道枚举 | `src-B6VfM4vn.js:3:1736` |

### 安卓壳

| 事实 | 位置 |
|---|---|
| `ZCodeShell` 仅 `postMessage/config` | `WebAppBridge.kt:9-18,22-25,41-76` |
| 桥挂载/摘除 | `MainActivity.kt:719-728` |
| `MODE_SAVE` 未实现 | `MainActivity.kt:539-544` |
| DownloadListener → enqueue | `MainActivity.kt:561-563` |
| 非 http(s) 直接放弃 | `MainActivity.kt:579-582` |
| blob/data 拒绝规则 | `DownloadPlan.kt:49-56` |
| blob 拒绝单测 | `DownloadPlanTest.kt:20-28` |
| WebSocket 只观测并调用原始 send | `inject.js:423-518` |
| 只读壳不主动开桥 | `inject.js:1039-1040` |
| 入站仅被动观察 | `inject.js:1248-1257` |

---

## 十、回验与未验证项

### 已执行的静态回验

一段只读 Node 检查已通过，确认：

- 主 bundle SHA-256 与 manifest 一致；
- 目标目录无 source map；
- `KRt/qRt/YRt/uxr/fxr` 的关键分支与报告一致；
- `uxr` 在 `click()` 后立即 `success:true`，且没有下载回调；
- `fxr.saveFile === uxr`、`canOpenLocalFiles === false`；
- `file` 通道枚举存在；
- `ZCodeShell` 仍只有两个 `@JavascriptInterface`；
- `DownloadPlan` 仍拒绝非 http(s)，blob 拒绝单测仍存在；
- 注入层没有 `platform-request/requestPlatformMethod` 实现。

### 未验证 / 未知

- 未在安卓真机或模拟器上实际点击“另存为”；没有运行时日志证明某次设备具体走了哪条路由。
- 未验证当前设备 WebView 是否会把所有 `blob:` 都回调给 DownloadListener；第七节结论是条件性的：**一旦进入该 listener，当前壳会丢弃且 JS 仍成功**。
- 桌面端/server 的 `file` 通道实现、`platform-request` 响应端实现不在本 web bundle，无法从这些文件审计其内部文件系统错误。
- 没有 source map，压缩变量名只能按本 bundle 的引用关系追踪。
