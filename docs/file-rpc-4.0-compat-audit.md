# 4.0.0 网页与旧桌面端 file 通道兼容性审计

- 审计日期：2026-11-27
- 性质：只读静态审计；未修改应用代码，未在设备或桌面端复现。
- 对比目标：
  - `E:\Zcode_android\Reference_web\3.17.1`
  - `E:\Zcode_android\Reference_web\4.0.0`
- 旧桌面端旁证：
  - `E:\Zcode_android\archive\pre-3.16.1-auth\docs\_audit\desktop-extract\`
- 范围：仅 `file` 通道的 ChannelClient 值编码、请求/响应、`rpc-frame` 承载、`readFileRange` 契约，以及与该链路直接相关的版本/能力闸门。不对整个 4.0 应用协议做完整性背书。

## 一、结论先行

1. **3.17.1 与 4.0.0 的 file 通道二进制线格式没有发现不兼容。** 请求/响应类型常量、header/args 编码、值 tag、`rpc-frame` 分片与 ack、`bridgeGeneration`/`recoveryId` 身份字段均一致。
2. **4.0.0 不是到 4.0 才改用 `file.stat/readFileRange`。** 3.17.1 的同一“另存为”读取函数已经完整执行 `stat → 1 MiB 分段 readFileRange → 二次 stat`，4.0.0 只改了压缩后的函数名/变量名。
3. **旧桌面端有直接实现证据。** 已审计的 pre-3.16.1 桌面产物已经注册 `file` 通道，`readFileRange` 接收 `{path, offset, length}` 并返回 `new Uint8Array(...)`；其 ChannelServer 仍使用 100/101/102/103 与 200/201/202/203/204，值编码仍使用 tag 0～6。
4. **没有静态证据要求壳修改 file RPC 线格式。** 当前更合理的定位方向是：桌面端是否实际响应、路径/权限、桥是否就绪、文件是否在两次 stat 间变化、传输是否丢分片/ack，或 Blob 落盘阶段；这些都需要运行时证据区分。
5. **唯一有直接依据的壳侧兼容回退是官方版本路由，不是协议转译。** 壳应继续使用 bootstrap 学到的 `desktopAppVersion` 作为 `app_version`，让官方入口选择与桌面端配套的前端；不要伪造 `file` RPC，也不要把 `readTextFile`/`readBinaryPreview` 当成等价全文件读取替代。
6. **仍缺运行时证据。** 尚未证明用户现场“旧桌面端”的确切版本、最终加载的 bundle、`file.stat/readFileRange` 的实际请求/响应字节与错误码，因此不能断言现场弹窗的唯一根因。

## 二、证据口径与文件身份

主 bundle 无 source map。下文 `@数字` 表示 0-based JavaScript 字符串索引；ASCII 主 bundle 中该值等于字节偏移。可读 Kotlin/JS 源码使用 1-based 行号。

| 证据 | SHA-256 |
|---|---|
| `Reference_web\3.17.1\assets\index-Dwhx77cK.js` | `149691e76443c3983b3aa8930ad1563f86892bbe84538cd211b866feeb3127b6` |
| `Reference_web\3.17.1\assets\validation-B0HfQ5gr.js` | `ddfec687541aab5be29a2522a460372074748b98cbb205cbed07b4a1810ce3c0` |
| `Reference_web\3.17.1\assets\src-BSClmRM9.js` | `a3a78d4bc463ebd831f516dcf6d6aab3d930af96fed75a2b9ff4ef4ca9533484` |
| `Reference_web\4.0.0\assets\index-FxFL5k5N.js` | `ebe9f36907f2b89319d6057bb02f86f2f1eb3e7c9d7e962ba269ae0728626d0c` |
| `Reference_web\4.0.0\assets\validation-DzR_QiMq.js` | `71d4da4286235abbadef04e4eef3ddb9eea2b9fb93002056e5d0441b3cfc51e3` |
| `Reference_web\4.0.0\assets\src-B6VfM4vn.js` | `701a1c7307b9675e3c8b4bfd2ff52503a83c80fe7ce1935c07c07b3f5a0a6079` |
| 旧桌面 `desktop-extract\chunk-WNM2RERY.js` | `5c6b7f389283dadf7acd569aab701f1ab0dc6abec187ed42176650bcfeb82dab` |
| 旧桌面 `desktop-extract\chunk-OUCOFHX4.js` | `e87794b90a7b781003406d13d59a53903443818e5a133f8dfd26cd8a41b58cb1` |
| 旧桌面 `desktop-extract\host-index.js` | `dfa58d6a16de14c5cc43a0d0bc0c8f8d7da6f50d7454d987841e35203efa6fe3` |

辅助 REA 静态分析因 7 MiB 级主 bundle 耗尽 1 GiB 分析 worker 堆而未形成可用语义图；结论不依赖 REA 推断，而是依赖下述直接源码片段、旧桌面产物和归一化一致性检查。REA 记录：3.17.1 `ev_2178dee0e96992f120c80d81a740b5f26bde18da653a6bb5966ba7eb27de652e`，4.0.0 `ev_9768a6b948a41b42640985cbcaa0ff692f076bbe6ce22629fde553108461a7c4`。

## 三、ChannelClient 请求/响应与值编码

### 3.1 类型常量完全一致

3.17.1：`index-Dwhx77cK.js:49`，`Du`/`Ou` 枚举，起点约 `@259131`。  
4.0.0：`index-FxFL5k5N.js:287`，`M_`/`N_` 枚举，起点约 `@752035`。

| 方向 | 名称 | 数值 | 两版 |
|---|---|---:|---|
| 请求 | Promise | 100 | 一致 |
| 请求 | PromiseCancel | 101 | 一致 |
| 请求 | EventListen | 102 | 一致 |
| 请求 | EventDispose | 103 | 一致 |
| 响应 | Initialize | 200 | 一致 |
| 响应 | PromiseSuccess | 201 | 一致 |
| 响应 | PromiseError | 202 | 一致 |
| 响应 | PromiseErrorObj | 203 | 一致 |
| 响应 | EventFire | 204 | 一致 |
| 响应 | EventError | 205 | 一致 |

旧桌面 `chunk-WNM2RERY.js:@8640` 的 `ChannelServer` 同样只分发 100/102/101/103，成功/错误/事件响应同样使用 201/202/203/204。

### 3.2 header 与 args 的二进制布局

两版 `sendRequest` 都是：

```text
value([reqType, requestId, channelName, method])
value(arg)
```

- 普通 call 的 `arg` 是 args 数组；`fileService.stat({path})` 在线路上是 `[{path}]`，`readFileRange({path,offset,length})` 在线路上是 `[{path,offset,length}]`。
- 事件 listen 的 arg 是自由形态；cancel/dispose 发送两元素 header 后跟 undefined。
- 响应是 `value([respType, requestId])` 后跟一个 data value；Initialize 只有 `[200]`。
- 不是“先写 header 长度再写 header”，而是两个连续的值编码。

证据：
- 3.17.1 `index:51`，`sendRequest` 约 `@262016`；`onBuffer` 约 `@262855` 附近。
- 4.0.0 `index:289`，`sendRequest` 约 `@754920`；`onBuffer` 约 `@755757` 附近。
- 两版动态服务 Proxy 都把普通方法调用转换为 `channel.call(method, args)`。

### 3.3 值 tag、varint 与 bytes

| tag | 类型 | 编码 |
|---:|---|---|
| 0 | undefined | 无负载 |
| 1 | string | varint 字节长度 + UTF-8 |
| 2 | `Uint8Array`（枚举名 Buffer） | varint 字节长度 + 原始字节 |
| 3 | VSBuffer 包装对象 | varint 字节长度 + 原始字节 |
| 4 | array | varint 元素数 + 递归值 |
| 5 | object/其它 number | varint JSON 字节长度 + JSON |
| 6 | int32 | 无符号 LEB128 varint |

补充：
- 两版完全一致地支持嵌套在 JSON 中的 `Uint8Array`：tag 5 内使用 `{__zcode_rpc_nested_uint8array_v1:true, base64:"..."}`。
- `readFileRange` 的返回值是响应 data 的顶层值，不走嵌套 JSON 包装。
- 旧桌面 `chunk-WNM2RERY.js:@6550` 的 `serialize`/`deserialize` 使用同一套 tag 0～6 和同一 nested-Uint8Array 标记。
- 旧桌面 `readFileRange` 明确返回 `new Uint8Array(...)`，因此会走 **tag 2**，不是 tag 3。

### 3.4 最小归一化检查

对两版直接源码片段仅替换压缩变量名/函数名后做字符串比较，结果：

| 片段 | 结果 | 归一化后 SHA-256 |
|---|---|---|
| 另存为读取函数 | 相同 | `2cd2c378520b8a47ae1b7ddd411ad3f7006709dea6a0755dbb37ac7b459cd980` |
| value encode | 相同 | `bf3b4e7d2e245c5d37e434abdacd6d8b1f502d504fd986f220458265d0c1c445` |
| value decode | 相同 | `aaffb2de3be61ece14f389ef3693dfd7d612cceb434aff0ca8e725039d85ff29` |
| ChannelClient sendRequest | 相同 | `0c74da89a1b5c93d2c933f1adbf55479a905097238cef569d92ae76b8606f4cc` |
| ChannelClient onBuffer | 相同 | `9b7d77bba5af20aca1729356f9a159c2ef311bbf88b979af99a078e98fa7ab88` |
| rpc-frame processInbound | 相同 | `b69a83ca4919260fc480a60c4f296d2a86732baf26666c3dcce36ab9060debe4` |

## 四、rpc-frame 分片、ack 与恢复身份

### 4.1 schema 与限制一致

3.17.1：`validation-B0HfQ5gr.js`，`dh` 限制对象约 `@155418` 之后，`vh`/`yh` schema 约 `@168717` 起。  
4.0.0：`validation-DzR_QiMq.js`，`pg` 限制对象约 `@166395` 之后，`bg`/`xg` schema 约 `@179749` 起。

| 字段/限制 | 两版取值 |
|---|---|
| 外层 Relay envelope | `{type:"data", payload, client_ts?, server_ts?}` |
| 物理 envelope 上限 | 1,048,576 字节 |
| 逻辑 message 上限 | 16 MiB |
| 逻辑分片上限 | 64 |
| assembly 超时 | 30,000 ms |
| ID 字符上限 | 256 |
| `seq` / `messageSeq` | 正 safe integer |
| `fragmentIndex` | 0～63，且小于 fragmentCount |
| `fragmentCount` | 1～64，且不大于 messageBytes |
| `messageBytes` | 1～16 MiB |
| checksum | `{algorithm:"crc32", value:"8 位小写 hex"}` |
| `dataBase64` | 规范 base64，非空，canonical re-encode 必须相同 |

`rpc-frame` payload 字段为：

```text
zcode_type, bridgeSessionId, bridgeGeneration?, recoveryId?,
seq, messageSeq, fragmentIndex, fragmentCount, messageBytes,
checksum, dataBase64
```

### 4.2 ack 行为一致

主 bundle 中两版 `processInbound` 归一化后完全相同：

- 收到完整 message：先交付 ChannelClient，再 queue ack。
- ack payload 为 `{zcode_type:"rpc-frame-ack", ...identity, ackMessageSeq}`。
- 多个待确认 ack 合并为较大的 `messageSeq`。
- 重复完成 message 可重新 ack。
- ack 大于本方已完整发送的 messageSeq 时进入 `remote.rpcFrame.futureAck` degraded。
- 45 秒 replay/ack grace 超时会 degraded；参数上限还有 1 MiB 高水位、256 KiB 低水位、32 MiB replay buffer。

证据：
- 3.17.1 `index:649`，`Snr` 类约 `@6733xxx`，`processInbound` 约 `@6739482`。
- 4.0.0 `index:763`，`Exr` 类约 `@7152xxx`，`processInbound` 约 `@7158966`。

### 4.3 bridgeGeneration/recoveryId 不是 4.0 新增必填项

- 两版 identity schema 中 `bridgeGeneration`、`recoveryId` 都是 optional。
- 两版构造 transport identity 时都只在值非 undefined 时写入。
- 两版接收帧都用三个字段的严格相等做身份匹配：`bridgeSessionId`、`bridgeGeneration`、`recoveryId`。
- 旧桌面 `chunk-OUCOFHX4.js:62`（约 `@578784`）已经包含完全相同的 optional identity 与 rpc-frame/ack schema；其 `maxFrameBytes` 也是 1 MiB。

因此，**4.0 没有要求旧桌面新增这两个字段**。运行时真正要核对的是同一桥的 ready/open 与后续帧是否使用同一组 identity，而不是壳擅自补值。

## 五、readFileRange 参数、返回与保存链

### 5.1 网页调用契约

3.17.1：`index-Dwhx77cK.js:412`，`uHt` 约 `@2796028`。  
4.0.0：`index-FxFL5k5N.js:359`，`KRt` 约 `@2481885`。

两版逻辑相同：

```text
stat({path})
→ 必须 type === "file"
→ size 必须是非负 safe integer
→ size > 50 MiB 抛 file_too_large
→ 每次 readFileRange({path, offset, length: min(1 MiB, remaining)})
→ 返回 0 字节或超过请求长度抛 file_changed
→ 二次 stat，type/size/mtimeMs 必须一致
→ 返回完整 ArrayBuffer
```

请求例子：

```text
channel = "file"
method  = "readFileRange"
args    = [{ path: "...", offset: 0, length: 1048576 }]
```

响应契约：

```text
成功：[201, requestId] + tag 2 Uint8Array
错误：[202, requestId] + Error 的 JSON 对象
非 Error 拒绝：[203, requestId] + 任意值
```

4.0 保存链使用 `o.byteLength` 和 `i.set(o, a)`；3.17.1 同一函数也使用相同写法。tag 2 解码为 `Uint8Array`，可直接复制。

### 5.2 旧桌面端直接实现

`host-index.js:25`：

- `async stat(l)` 约 `@146686`：返回 `{path, type:"directory"|"file", size?, mtimeMs?}`。
- `async readFileRange(l)` 约 `@148399`：
  - `offset = max(0, trunc(offset))`；
  - `offset >= size` 返回空 `Uint8Array`；
  - `length` 默认 256 KiB，clamp 到 1～1 MiB；
  - 读取 `min(length, size-offset)` 字节；
  - 返回 `new Uint8Array(P.subarray(0, bytesRead))`，约 `@148719`。
- `createFileService` 约 `@150277`，该方法属于已注册的 `file` 服务。

旧桌面 `ChannelServer`（`chunk-WNM2RERY.js:@8640`）把 Promise 成功响应编码为 `[201,id] + data`；`serialize` 对 `Uint8Array` 使用 tag 2。该旧端不存在“方法缺失”或“返回类型不是字节数组”的静态不兼容。

边界说明：这直接证明的是仓库内 pre-3.16.1 桌面产物，不等于证明现场每一版旧桌面端都相同；现场版本仍需抓 bootstrap 或桌面“关于”确认。

### 5.3 为什么不建议用其它 file 方法替代

旧桌面虽有 `readTextFile` 和 `readBinaryPreview`，但它们不是 `readFileRange` 的等价回退：

- `readTextFile` 有文本/二进制判定，默认 128 KiB、最高 256 KiB，不能保证任意文件原字节。
- `readBinaryPreview` 是 preview 语义，旧端上限 25 MiB，且返回 base64 包装，不是 50 MiB 内通用全文件读取契约。
- 在壳内伪造这些响应会改变文件内容、大小限制和错误语义，属于不安全的协议猜测。

## 六、desktopAppVersion 与能力协商

### 6.1 版本闸门是“相等”，不是“最低 4.0”

3.17.1 `Pir`：`index-Dwhx77cK.js:649`，约 `@6808812` 之前。  
4.0.0 `pCr`：`index-FxFL5k5N.js:763`，约 `@7230589` 之前。

两版逻辑一致：

```text
读取 bootstrap.desktopAppVersion
若非空，且 pathname === "/remote/v4"
且 URL app_version !== desktopAppVersion
→ 把 app_version 改为桌面版本
→ 页面未就绪则整页导航；已就绪则阻断式提示
```

没有 semver “>=4.0.0” 判断。静态源码只能证明“不一致会改 URL/阻断”，**不能证明官方服务器收到旧 app_version 后一定返回旧 bundle**；这一点要抓最终 URL 与响应资源 hash 验证。

### 6.2 file 通道没有独立的能力协商门槛

- 两版都无条件创建 `fileService = toService(client.getChannel("file"))`。
- `stat/readFileRange` 调用前没有 `desktopAppVersion` 或 file capability 位检查。
- 两版 conversation `clientHello` 都使用 `protocolVersion:3`、`appVersion:"unknown"`；4.0 只多观察/上报 `pluginDiscoveryUi` 等 conversation 能力，与 file 通道无关。
- 远程服务选择会受 workspace bridge 是否就绪影响，但这是连接/服务状态，不是 4.0 新增的 file 线格式版本。

## 七、最小、安全的壳侧回退

### 推荐：只做版本路由，不改协议

壳已经有直接依据的实现：

- `DesktopVersion.kt:27-38`：只学习 bootstrap 中合法 `desktopAppVersion`，不猜、不持久化。
- `DesktopVersion.kt:52-67`：加载/重载时拼接或替换 `app_version`。
- `MainActivity.kt:658/783/804`：实际 `loadUrl` 调用 `DesktopVersion.withAppVersion(url)`。
- `ShellRuntime.kt:2587-2592`：接收注入层上报的 `desktopversion` 并学习。

因此最小安全回退是：

1. 保持现有版本学习与 `app_version` 拼接逻辑。
2. 让官方页面闸门/官方服务器选择与桌面端配套的前端。
3. 若现场必须强行运行 4.0 bundle，则先抓运行时证据；不要为了“兼容”改写 ChannelClient 或 rpc-frame。

### 不建议：壳代理 file RPC / 伪造字节

- 壳不拥有远端桌面文件句柄，无法安全解析任意桌面路径、权限和符号链接边界。
- 改写共享桥上的二进制帧会同时影响页面其它 ChannelClient 请求，风险远大于收益。
- Blob 保存回退发生在 `readFileRange` 成功并生成 Blob 之后；它不能修复源文件读取 RPC 失败。
- 若运行时确认旧桌面明确返回 method-not-found，安全选择是升级桌面或使用官方对应版本前端，而不是壳侧猜测字节格式。

## 八、运行时取证清单（当前缺口）

按以下顺序抓一次即可判定根因：

1. **版本与资源身份**
   - 桌面端确切版本；
   - bootstrap 的 `desktopAppVersion`；
   - 页面最终 URL 的 `app_version`；
   - 最终加载的主 bundle 文件名与 SHA-256，确认是否真的在运行 4.0.0。
2. **桥与 identity**
   - `workspace-bridge-ready` 的 `bridgeSessionId`、`bridgeGeneration`、`recoveryId`；
   - 后续 `rpc-frame`/`rpc-frame-ack` 是否使用同一组 identity；
   - 是否出现 `bridge-degraded`、gap、futureAck、ackGraceExceeded。
3. **ChannelClient 逻辑消息**
   - 重组后的 request header 是否为 `[100,id,"file","readFileRange"]`；
   - args 是否为 `[{path,offset,length}]`；
   - response 是 `[201,id]+tag2`、`[202,id]` 还是 `[203,id]`；
   - 记录错误 message/name/code、返回 byteLength、request id 与耗时。
4. **文件边界**
   - 同一旧桌面、同一路径分别用 3.17.1 与 4.0.0 测试；
   - 至少覆盖小文件、1 MiB、1 MiB+1（跨 rpc-frame 物理分片）和空文件；
   - 核对路径权限、文件是否在两次 stat 间被修改。
5. **失败阶段映射**
   - `file.stat` 失败：桥/file 服务/路径/权限问题优先；
   - stat 成功但 read 失败：检查方法响应、权限、桌面策略；
   - read 成功但二次 stat 失败：文件变化或 stat 契约问题；
   - 有 `[201]+tag2` 且字节正确仍弹窗：转向 Blob/壳保存阶段；
   - 无响应：转向传输、ack、重组或桌面进程状态。

## 九、最终判定

- **线格式是否不兼容：否。** 在已检查的 3.17.1、4.0.0 与 pre-3.16.1 旧桌面产物之间，没有发现 file 通道协议差异。
- **是否要求壳改协议：没有静态依据。** 不建议改 ChannelClient 常量、tag、header、rpc-frame 或 identity。
- **4.0 是否要求更高 desktopAppVersion：未发现。** 页面做的是版本相等闸门；4.0 file 方法没有最低版本或能力位门槛。
- **最小安全回退：保持官方版本路由，运行时抓不到证据就不做协议转译。**
- **现场根因：未验证。** 需要上述运行时请求/响应与最终 bundle 身份才能定论。
