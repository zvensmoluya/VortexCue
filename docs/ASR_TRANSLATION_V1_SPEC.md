# VortexCue 同步文字、翻译与 ASR V1 规格

> 状态：内核实施与验收契约；当前产品行为仍以 `GUIDE.md` 为准
>
> 产品边界以 [`GUIDE.md`](GUIDE.md) 为准；本文细化同步文字领域的接口、持久化、网络、媒体和恢复行为。

## 1. 目标与边界

V1 建立独立的“同步文字”领域模块。已有可用文字时直接翻译；没有可用文字时，通过 OpenRouter ASR 生成原文，再按用户选择的方案翻译。任务可以排队、重排、暂停、恢复并跨进程续跑，成功结果直接进入 Player / Glow，不要求导入或导出 SRT。

```text
ExistingTrack / EmbeddedTrack ───────────────────────────────┐
                                                             ├─ published source ─ translation ─ paired result
AudioTrack ─ decode ─ ASR ─ Source Preparation ─ final source┘                         │
                                                                                       └─ Player / Glow
```

V1 不包含：

- 翻译记忆、字幕编辑器、导出和自定义 prompt；
- 在线模型目录、自动 provider fallback 或自动批量生成；
- 本地 ASR、ffmpeg、账号、应用代付额度或代理转发；
- 为厂商增加协议之外的业务分支；
- 完整任务历史中心。完成任务从任务抽屉退出，只保留结果与 provenance。

## 2. 领域契约

### 2.1 方案与请求

`SyncTextScheme` 是一个命名完整方案，保存：

- Whisper 或实验性的 Qwen3 ASR 1.7B、MAI-Transcribe 2.5、Voxtral Mini / Small 3.1、Scribe v3。
- ASR 凭据引用；
- 翻译协议、HTTPS Endpoint、Model 和翻译凭据引用；
- 默认目标语言与展示模式。

内部保留多个方案及一个默认方案。配置页只维护当前方案。翻译连接由凭据 ID 标识，绑定协议、地址、可选名称和 User-Agent。模型偏好按 `(credentialId, model)` 保存思考强度、OpenRouter 路由和最近使用时间。当前选中行还保存共享目标语言，供尚未配置 ASR 时恢复。完整方案和选中行在同一事务内更新，执行任务仍以方案为准。

切换模型只影响新任务。替换翻译 Key 时创建新的凭据 ID，同源编辑保留模型偏好。跨源编辑需新 Key 并清空旧选择。继续或重试原任务时沿用该 attempt 的配置快照和密钥引用。删除连接同步移除其模型偏好，仍被其他方案、任务或 ASR 引用的密钥继续保留。

`GenerationRequest` 的输入只有：

- `ExistingTrack(trackId)`：现有外挂、私有副本或已生成结果的原文；
- `EmbeddedTrack(trackId, embeddedTrackId)`：从容器物化的内嵌文字；
- `AudioTrack(audioTrackId)`：从媒体音轨生成原文，多音轨时必须显式选择。

输出只有：

- `SourceOnly`；
- `Translated(targetLanguage, presentationMode)`。

`TextPresentationMode` 只有 `TargetOnly` 与 `SourceTarget`。`SourceTarget` 中目标译文在上，原文在下且视觉更弱。

### 2.2 队列与结果

`GenerationTaskSummary` 对 UI 公开队列位置、阶段、已提交进度、网络等待、暂停、需处理、同方案阻塞，以及从持久化运行事实与当前 work unit 投影出的活动状态。`SyncTextRepository` 负责提交、去重、重排、暂停、恢复、删除、换方案与观察状态；Compose 只消费 `StateFlow<SyncTextUiState>` 并发送 `SyncTextAction`。`generation_runtime_status` 与提交进度相互独立：前者可以说明提取、等待模型、接收正文、校验或重试，后者仍只随已登记 Artifact 的完成单元单调推进。

`GeneratedTextResult` 保存同一时间轴上的 source / target 配对，不使用 primary / secondary 两条普通轨模拟翻译对照。`TimedTextLocator.GeneratedResult` 通过稳定 generated slot 接入内容目录；slot 以 `(contentId, targetLanguage)` 定位当前结果，因此多个目标语言可以共存，也不伪造 URI。

以下不变量必须由 Repository 与 Room transaction 保证：

- 同一内容和目标语言最多存在一个未终结任务；重复提交返回原任务；
- 重新生成期间旧结果继续可用；新结果及文字轨引用只在发布事务中原子替换；
- ASR 连续完成前缀只发布 Partial；完整 ASR 经过 Source Preparation 后才发布 Final source，随后再翻译；翻译失败不撤销正式原文；
- 换方案创建新 attempt，复用已完成的原文 / ASR 成果，清空并重做翻译；
- 一个结果不得混用不同模型、policy 或 attempt 的输出。

## 3. 持久化、Revision 与私有资产

Room v20 使用关系表表达 credential metadata、translation connection、translation model preference、scheme、task、不可变 task snapshot、attempt、ASR window、source preparation checkpoint、translation batch、request attempt、generated slot / result、runner lease、queue control、diagnostic event、Artifact metadata、Timeline revision 和 revision-artifact manifest。任务表额外保存可变的计费网络许可和当前网络等待原因，不通过改写 immutable snapshot 表达运行期授权。不得重新引入聚合 JSON 快照或把完整 cue 正文存入 Room。

正文统一保存到 `noBackupFilesDir/text_artifacts/<kind>/<prefix>/<artifactId>.bin`。Artifact ID 是完整确定性 envelope 的 SHA-256；envelope 包含 magic、schema / codec / canonicalizer version、kind 和长度前缀 payload。decoder 必须拒绝未知版本、损坏、截断和 metadata/hash 不一致。SRT / VTT / ASS / LRC 仅是导入边界格式，不再作为内部 checkpoint 或 result 协议。

- ASR window 发布 `AsrWorkUnitOutput`，Source Preparation 发布 `SourcePreparation`，translation batch 发布 `TranslationWorkUnitOutput`；Artifact 文件发布成功后，Room transaction 才能登记引用和完成状态；
- Partial source revision 记录连续完成前缀的时间轴快照。原始 ASR 窗口继续用作 checkpoint。完整 ASR 的稀疏修改写入 `SourcePreparation`，v4 保留旧字段并将 `SourceContext` 留空。应用修改后的正式原文由单个 `FinalTimeline` 发布。
- target 保存 `TranslationDelta`，并固定 source revision ID/hash；source 与 target 使用相同 cue ID 和时间范围，不得跨 source revision、attempt 或 policy 混合；
- `GeneratedTextResult` 保存 source / target revision，slot current result、generated track、结果和任务状态在 publication transaction 中原子切换；
- 播放只通过 `TimelineRevisionReader` 顺序解码 publication 并在内存中按位置解析。

原始响应、临时 WAV / PCM 和诊断正文使用独立私有目录，不进入 Timeline Artifact GC。原始响应按 request attempt 的现有保留期限清理；暂停与需处理任务通过 Room 引用保留 WorkUnit Artifact；最终结果保留上游真实 usage / cost 与 provenance。恢复只重新执行没有已提交 Artifact 的 WorkUnit，损坏引用进入 `Storage / NeedsAttention`，不静默重复 provider 请求。

Artifact GC 以 Room 可达图为准：当前 Track / slot publication、target 固定的 source revision，以及 active / paused / needs-attention 任务恢复资产为 root。不可达 metadata 先记录 `gcCandidateSinceMs`，持续不可达满 24 小时后才删除；未注册文件按文件年龄使用同一宽限。启动审计同时处理 missing、orphan、未知 codec/schema 和损坏引用。

API key 由 Android Keystore 中的 AES-GCM 主密钥加密，密文位于 `noBackupFilesDir`。备份规则排除 Room、WorkManager 数据库、生成文字、字幕缓存、任务工件和凭据，只允许少量显示偏好备份。

v17→v18 在 `generation_attempt` 新增 `translation_request_count`。迁移时按 attempt 统计 `sync_text_request_attempt` 中仍保留的 `stage = 'Translating'` 记录，旧版未落库或已清理的请求无法追溯。Artifact 编码不变。已发布的原文、译文及旧 checkpoint 保持可读，升级不触发重新生成。数据库迁移范围见[产品指南](GUIDE.md)。

## 4. 语言与翻译 policy

语言统一使用规范化 BCP-47。ASR 源语言是冻结到任务 snapshot 的单次运行属性，默认自动检测，并允许明确选择日语、英语或简体中文；目标语言允许搜索语义下的常用选择和自定义 tag。`zh` 显式归一为 `zh-CN`，`zh-Hant` 等 tag 不套用简中风格。明确选择简体中文的 ASR 结果在 Source Preparation 前执行本地确定性繁转简，自动检测不隐式选择中文脚本。

### 4.1 策略与快照

新任务使用原文准备和翻译策略 v4。翻译 revision 为 `vortexcue-translation-v4`，请求 schema 为 2。策略版本和提示词资产版本分别管理。

| 用途 | 资产 | 策略版本 | SHA-256 |
| --- | --- | --- | --- |
| 原文纠错 | `source-preparation.system.v3` | 4 | `43c165f64f413a669ee908b8a2b6a9aa3c15902bf4feae4b057f92862a12c3ec` |
| 翻译 | `system.v3` | 4 | `2f66de8e3eb70dc09a0f442343d7f2b43100a8efda01fe9536e2a45b1c983a6c` |
| 简中风格 | `style.zh-CN.v3` | 3、4 | `599dddf9486a6fb5a1822dc2135dd090337838c2e4674aab2df36c26c62e910a` |
| 旧版原文准备 | `source-preparation.system.v2` | 2、3 | `ed3801e4a778918037d3e4db5e05570fcf8b27e7f2d2ec50a4830eb0e538d1e6` |
| 旧版原文准备 | `source-preparation.system.v1` | 1 | `dcf4ee6bd866c35ea5c261fd33ba7b9f1ac353b8d64bea190ebb97ad0ce702e0` |
| 旧版翻译 | `system.v2` | 3 | `0caef8f6f9f2a28e951196c67b8852c4307c9232596786549e7ea702e5352029` |

只有规范化后的 `zh-CN` 叠加简中风格。非词汇语气标记、网络速记等用自然中文或标点表达，保留原文中的真实括号，不新增舞台说明、情绪标签或译者注。

### 4.2 原文准备

已有可用原文的翻译任务跳过这一步。新生成的完整 ASR 时间轴按以下顺序处理。

1. 对完成语言正规化的时间轴计算输入 hash，保留未压缩的窗口 Artifact。仅在 v4 的原文准备副本上压缩单条字幕内的异常循环。重复单元为 1–12 个 Unicode 码点，精确连续重复至少 6 次，完整重复部分至少占 24 个码点且覆盖该条 60% 以上。若重复部分已达 256 个码点，则不要求覆盖比例。保留前 4 次并加省略号，保留循环前后正文。仅在行末剩余内容恰为半截重复单元时一并省略。短重复、不同字幕间的重复、没有回环的长对白均保留。
2. 本地移除明确标记的声音事件。Whisper 可疑短语仅加标记，模型须结合前后文和出现位置判断是否属于幻觉。
3. 已配置翻译模型时，以独立的 `Low` 思考档位发一次完整识别稿。请求按原顺序从 1 编号，附必要标记，不发送时间戳和稳定 ID。模型只纠正证据明确的误识别，保留存疑内容，不提取术语、角色信息或 `SourceContext`。仅当 HTTP 400 或 422 明确拒绝 `reasoning` 或 `thinking` 控制参数时，允许省略该参数兼容重发一次。超时、空输出和其他错误不自动重发。
4. 响应只接受含 `patches` 数组的 JSON 对象。以数字 `cue_id` 回指本次请求的字幕，`DROP` 删除明显幻觉，`REPLACE` 给出整条修正后的原文。忽略未改变原文的替换。拒绝未知、重复或由本地规则删除的编号。有效模型修改数不得超过 `max(12, floor(原始条数 / 4))`，本地清理不计入。该限制只在收到响应后校验。
5. 以稳定 ID 保存修改，保留原文的时间范围，不新增、拆分或合并字幕。删除对应时段留白。未配置模型或纠错失败时以本地清理结果继续。已提交的 checkpoint 按输入 hash、策略版本和提示词 hash 复用，校验不一致时停止恢复，不重新请求。

### 4.3 翻译与发布

v4 只读取正式原文。即使旧原文附有 `SourceContext`，新翻译也不发送它。对保留旧版准备 checkpoint 的 ASR 原文，仅在送入模型前压缩异常循环，不修改已发布原文、手动导入字幕或时间轴。各批次相互独立，不读取前一批译文，也不反向修改原文或记忆。

- **先安排正文。** 每批最多 120 条，提示词、协议开销、编号、正文和邻文合计的估算输入上限为 32,000 token。应用自动分批，并在发送前再次检查完整提示词。无需按模型配置或用满预算，模型实际可接受的输入量可能更小。预计输出以 4,096 token 为分批软目标，单条不可拆的字幕可以超过该目标。若提示词和一条正文已超出输入预算，则在发出翻译请求前停止。实际用量以上游记录为准。
- **再补相邻原文。** 从近到远选取至多前 80 条、后 40 条。邻文的估算用量取本批带编号的正文用量和剩余输入预算中的较小值作为上限。空间不足时裁剪邻文，保留正文。最多并发 4 个请求，在不增加批数的前提下均衡预计输出量，不为填满并发额外拆批。
- **只给待译行编号。** `TRANSLATE_ONLY` 中使用从 1 开始的批内数字编号。`CONTEXT_BEFORE` 与 `CONTEXT_AFTER` 只读且无编号。少量补译保留原批编号。校验通过后再映射回稳定 cue ID 和原时间范围，不按返回顺序猜测。
- **分开处理拒译和可恢复错误。** 一旦识别到协议明确拒译或正文中的拒译答复，即停止本次翻译，不自动重试、不补译、不发布拒译内容。其余响应严格检查漏行、重复或未知编号、空译文、解释性正文、协议标记和极端异常输出。对可重试的网络错误，每次翻译操作连同首次请求最多尝试 3 次。格式恢复最多一次，少量坏行只允许一次合并补译。明确的容量错误才允许局部二分，单条不再拆分。
- **限制额外请求。** 按当前原文和安全分批规则计算基础批数 `N`。同一 attempt 的并发批次共享 `2N + 2` 次额度，包括网络重试、格式恢复、补译和拆分后的请求。恢复时按 `translation_request_count` 计算剩余额度，不足以处理待完成批次时停止。
- **发送前登记。** 取得并发许可并通过网络检查后，先在同一事务中扣减一次额度并插入请求记录，再调用协议适配器。结果回填原行。取消时标记 `Cancelled`，进程中断时可能只留下未完成的记录，两者都计一次。清理 7 天前的请求明细不会重置计数。登记次数是保守上限，即使最终未发出也会占用额度。实际计费以服务商记录为准。
- **按批提交，整片发布。** 每批完整校验后提交 Artifact 与 checkpoint。全部批次通过校验且与固定原文对齐后才发布正式译文。失败时不替换原有文字轨。

恢复时按 attempt 快照核对策略、请求 schema 和提示词 hash，复用已提交批次和持久化范围。v3 翻译继续使用 schema 1、稳定 ID 和旧版 `SourceContext`，只在缺失字面量 `cue-` 前缀且可唯一命中时做本地补全。旧分批计划若出现异常的请求放大，停止自动续发。不能静默切换策略、重复付费或把新旧策略结果拼在一起。

## 5. 翻译协议与网络

四种协议均为完整适配器，顺序为：

1. OpenAI Responses；
2. Anthropic Messages；
3. OpenAI Chat Completions；
4. Google `generateContent`。

Endpoint 可以使用界面模板或自定义 HTTPS 地址。Model 只允许手填或复用本地历史值，不拉取远端目录，不根据错误自动切换协议、模型或方案。

网络层使用单例 OkHttp：

- 默认发送 `VortexCue/<version> (Android)` 作为 `User-Agent`，不包含设备品牌、型号或 Android 小版本；方案可以为自定义翻译 Endpoint 保存可选覆盖值，值只允许最多 256 个可打印 ASCII 字符，并复制进 attempt snapshot；
- 仅当目标主机严格等于 `openrouter.ai` 时发送固定 `HTTP-Referer` 与 `X-OpenRouter-Title` 项目归属头，不把这些头发送给其他自定义 Endpoint；
- 禁止跨源重定向，连接失败不交给 OkHttp 隐式重试；
- 日志和诊断事件不得包含请求正文、响应正文或认证头。错误信息必须脱敏。
- 请求与响应使用 kotlinx.serialization 的结构化 JSON API；响应体上限 8 MiB；
- 翻译默认使用各协议的 SSE 流式响应，通过全局 `streamResponses` 开关兼容不支持流式的自定义 Endpoint。reasoning 只表示模型仍在处理，只有正文输出中实际出现的预期请求编号（旧协议为 cue ID）才计入 `N/M`。运行状态独立保存在 Room，切屏和进程恢复后继续显示。真实 reasoning 与 output delta 累计任务级、单调且持久化的近似 `≈ tokens` 活动量，重试时不归零。该值只表示流仍有输出。计费以提供商报告为准，完成进度以已提交批次为准。流式正文仍须收齐并校验后才能提交。
- Chat Completions / Responses / Anthropic 分别解析各自 SSE 事件；Google 使用 `streamGenerateContent`。WebSocket 不作为 V1 普通批次翻译传输协议；
- Responses 的普通 JSON 与流式 `response.completed` 共用正文提取规则。优先使用非空白的顶层 `output_text`，否则按顺序取 `assistant` 消息中的 `output_text` 文本块。兼容省略类型或角色的返回，过滤思考、工具调用和非助手消息。空白结束事件不覆盖已收到的译文，结构化拒译仍单独识别。
- 流式请求分别限制首次有效输出等待时间和相邻有效 delta 的空闲时间；收到有效 delta 后不得继续套用固定 120 秒总时长限制。非流式兼容路径仍使用有限的整体请求超时；
- OpenRouter ASR 的 base64 由流式 `RequestBody` 写出，不构造完整 base64 字符串；
- 只显示上游真实返回的 usage / cost，不根据模型名估造价格。

每个任务单独保存计费网络许可。任务默认只使用非计费网络；检测到计费网络时只让该项进入明确的许可等待状态，不影响其他可运行任务。用户允许本次任务后持久化许可、清除等待原因并立即重新调度。

## 6. ASR 与媒体

Whisper 是默认 profile。任务创建时冻结所选 profile、窗口参数和独立的 ASR 路由。官方 OpenRouter 转写地址支持自动路由和指定提供商。打开提供商列表时读取公开转写目录，仅显示当前模型下声明支持 `verbose_json` 和所需时间粒度的端点。允许回退时发送 `provider.order`，锁定时发送 `provider.only`。自动路由、自定义地址和 OpenAI 官方接口均不传此参数。

- Whisper 使用 300 秒上传窗口，其余识别模型使用 175 秒上传窗口。
- OpenRouter 的 Whisper、Qwen3 ASR 和两个 Voxtral 版本请求 `verbose_json` 与 `["segment"]`。两个 Voxtral 模型分别注册，复用同一套分段解析。缺少检测语言时沿用本次指定的语言。
- MAI 和 Scribe 通过 OpenRouter 请求 `verbose_json` 和 `["word"]`，按句末标点、超过 800 毫秒的停顿、6 秒或 72 字符上限分句。两者都将零时长标点附到前一词。明确空白的响应可以完成静音窗口，有文字却没有有效词时间轴时报告时间轴错误。
- Scribe v3 将窗口开头连续的零时长文字或标点按原顺序接到首个有时长的词前，后续零时长文字附到前一词。合并沿用有时长词的起止时间。整窗只有零时长文字、时间戳为负或结束早于开始时仍报告时间轴错误。Scribe 将 `jpn` 等语言码转成短码。
- 相邻窗口 3 秒 overlap，上传区间与结果所有权区间分离；
- 单请求 base64 编码上限 24 MiB；
- 容量失败只允许把原始窗口二分一次，子窗口不递归切分，再次容量失败按模型或供应商不兼容终止；
- 限流、超时、连接错误或 5xx 只重试同一窗口，不触发切分；
- ASR 最多并发 2，实际编码音频总在途不超过 32 MiB；
- 限流、超时、连接错误或 5xx 后，本次 runner 自动降为并发 1；
- PCM spool 最多保留两路在途和一路前视，暂停时删除未上传块。

OpenRouter ASR 收到 HTTP 2xx 响应后，先提取服务端报告的 `usage`，再解析时间轴。即使解析失败，也把可读取的用量和费用保存到本次请求记录，未报告的字段留空。

**Scribe v3 的本地恢复。** 继续原任务时，已完成的窗口沿用原 checkpoint。应用在启动并发识别前检查未完成的窗口。

1. 只检查同一 attempt、同一窗口按 `sequence` 排序的最后一次识别请求。该请求必须使用 Scribe v3，返回 HTTP 2xx，错误分类为 `Timeline`，且原始响应有文件引用并在 7 天保留期内。停止生成后新建任务或换方案创建新 attempt 均不能复用旧响应。
2. 校验响应文件名和字节数，使用原窗口计划和源语言重新解析本地响应。成功后按正常流程提交窗口 Artifact 和 checkpoint，无需再次上传该窗口。原请求保留错误分类，可从响应补齐缺失的用量和费用。重解析不新增网络请求记录，用量和费用只统计一次。
3. 有效期内已引用的文件丢失、校验失败或仍无法解析时，任务保持失败状态，停止本次恢复，不自动重发。没有匹配记录、没有文件引用或响应已过期的未完成窗口仍按正常流程请求服务，可能产生费用。

解码使用平台 `MediaExtractor` / `MediaCodec`，再通过现有 Media3 1.10.1 音频处理器转为 16 kHz mono PCM16 WAV。音频和视频都走同一管线；立体声与多声道显式混为 mono。确认页只读取轻量音轨元数据，多个音轨时不设置默认项，必须由用户明确选择。

内嵌文字使用 `media3-extractor` 物化为 cue。格式或样本不支持时任务给出可解释的媒体错误并保留 ASR 路径，不静默制造空结果。

代码对带明确括号或星号的声音事件标签执行确定性 `DROP`；版本化 Whisper 污染短语只生成 `SUSPICIOUS_PATTERN` flag，由全量扫描结合位置和上下文裁决。翻译阶段不得再次删除或修改 source cue。

## 7. 后台执行与阻塞

API 34+ 使用一个覆盖整条队列的 UIDT Job；API 26-33 使用唯一前台 `CoroutineWorker`。两条路径通过 Room lease 保证全进程只有一个 runner，不复用 `PlaybackService`。UIDT 提交必须检查 `JobScheduler` 返回值；后台条件不允许提交时保留进程内 deferred 状态，并在 Activity 真正进入前台后重试。

Debug 诊断以本地结构化事件记录调度、runner、任务、work-unit 和发布边界。Request attempt 必须关联具体 window / batch，保存操作序号、网络重试序号和开始时间。请求结束后记录结束时间和单调时钟测得的耗时。未收到完整结果时，未知的用量和费用留空。诊断默认不得写入 Key、认证头、请求 prompt、媒体路径或 cue 正文；原始响应仍按 7 天 TTL 独立保存，只有显式采集时才进入诊断包。

队列规则：

- 默认 FIFO；等待项可以重排；
- 单项暂停后 runner 继续下一项，另有持久化“暂停全部”；
- 媒体错误只阻塞该项；认证、scheme、model / protocol 或 policy 错误阻塞同方案任务；
- 其他方案继续运行；网络恢复后唤醒符合许可的等待任务；
- runner 与进程重建后从已提交的窗口、原文准备和翻译批次 checkpoint 恢复。不能把请求已发出或收到部分响应当成工作单元已完成。

UI 只通过可替换的 `AsrEngine`、`TranslationProtocolAdapter`、`CredentialStore`、`TextArtifactStore`、`RawResponseStore` 和 `SyncTextScheduler` 间接工作，不直接调用网络、Worker 或媒体解码器。

## 8. Player / Glow 行为

- 无现有文字选择时，成功结果自动成为 primary；已有手动选择时不覆盖用户决定；
- 生成结果可从现有文字轨入口选择；播放中发生结果替换时，到下一 cue 边界再生效；
- `TargetOnly` 只显示目标译文；`SourceTarget` 显示目标译文及下方较弱原文；
- 配对结果激活时占用完整文字表面并暂时隐藏独立 secondary；切走后恢复原 secondary 选择；
- 结果详情显示语言、模型、policy、hash、真实 usage / cost 与 provenance；不建立历史中心。

V1 UI 只增加方案编辑器、生成确认页、Home / Player 共用任务抽屉、结果详情和展示切换。继续复用现有文字轨入口，不在本轮重做整体视觉。

## 9. 固定依赖

- WorkManager `2.11.2`；
- OkHttp `5.3.0`；
- kotlinx-serialization-json `1.11.0`；
- Media3 保持 `1.10.1`，只补 `media3-extractor`。

## 10. 验收

自动化验证至少覆盖：

- 窗口完整所有权、overlap 去重、原始窗口单次二分、子窗口容量失败终止、并发字节预算；
- Scribe v3 合并开头的零时长文字，在整窗文字均无有效时长时报告错误。HTTP 2xx 响应解析失败也保留用量。恢复只使用同一 attempt 和窗口内未过期的响应，文件校验或重解析失败时不重发。
- 队列 lease、暂停 / 恢复、全局暂停、计费网络授权、同方案阻塞与原子结果替换；
- 新旧提示词 hash、单次原文纠错与兼容重发、异常循环压缩、事件标签、可疑短语、稀疏修改和旧版 `SourceContext` 读取。
- 正文优先的输入与输出预算、邻文裁剪、批内编号与稳定 ID 映射、拒译停止、格式恢复、少量补译、旧计划恢复保护、通用与简中策略。
- 翻译请求登记与结果回填、并发取消和进程中断后的额度恢复、旧库迁移和明细过期后保留计数。
- 四种协议的 URL、认证头、请求结构、响应解析、usage、错误分类、重试、跨源重定向和脱敏；
- Room 的不可变方案 snapshot、任务恢复、slot 替换、凭据引用约束、TTL prune；
- canonical cue 稳定 ID、binary codec 确定性、版本拒绝、损坏与截断检测；
- WorkUnit Artifact 恢复、preparation checkpoint、partial/final assembler、translation delta 对齐、source pin、publication 原子替换与两阶段 GC；
- 音频 / 视频、声道转换、多音轨选择、内嵌文字物化和失败回退。

合并前执行：

```text
gradlew.bat testDebugUnitTest
gradlew.bat lint
gradlew.bat assembleDebug
```

真机只做一次短主线：短媒体、Whisper、Responses、自动源语言、`zh-CN`、原文先发布、目标结果启用、纯译文 / 对照切换及重启恢复。

Qwen3 ASR、MAI-Transcribe、长媒体、重启中断、计费网络，以及 Anthropic / Chat / Google 的真实 Endpoint 进入后续人工矩阵，不阻塞首条 Whisper + Responses 主线。
