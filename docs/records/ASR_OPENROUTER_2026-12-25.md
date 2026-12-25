# OpenRouter 日语 ASR 实测（2026-12-25）

保留 Whisper large-v3 默认配置。Voxtral Mini 和 Small 3.1 使用分段时间戳，MAI-Transcribe 2.5 和 Scribe v3 使用逐词时间戳。常用 Qwen3 ASR 1.7B 时可以先试指定 DeepInfra。Qwen 3.1 Flash Filetrans 在这批录音上文字错误最少，但在 OpenRouter 上没有取得可以同步播放的时间轴。

## 样本与测量

使用仓库的 1.45 秒英文连接测试录音，以及 Lami 的 [Lux Japanese Speech Corpus](https://huggingface.co/datasets/Lami/Lux-Japanese-Speech-Corpus)（2025，[CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)）中的公开录音。日语取 `data/cleaned` 的 WAV，以 `metadata.csv` 的原文为参考。用 ffmpeg 转成 16 kHz 单声道 PCM16，在本地调节增益、拼接并插入静音。没有上传私人素材，没有调用翻译或原文清理。

- **分段**。22 秒音频中，在第 1、8、17 秒分别放入 `RECITATION324` 的 007、011、018。另做一版，三句分别衰减 18、27、36 dB。单独测试 12 秒数字静音。
- **对照**。将 `EMOTION100` 的 001、087、014、003、015、017、022、088、027、037、044、091、057、058、089、060、090、065、066、073、074 按此顺序拼接。开头留白 1 秒，各条循环应用 0、0、−12、−18 dB 增益，末尾循环添加 0、0.25、1.5、0、4 秒静音，总长 99.6875 秒。
- **计分**。每个模型使用一次成功响应的根字段 `text`，语言固定为 `ja`。对参考和识别结果做 NFKC 正规化，只保留 Unicode 字母与数字（Python `isalnum`）。用字符编辑距离除以参考的 334 个字符得到 CER。假名、汉字和数字写法差异计入错误。这里没有衡量语义错误率。
- **静音覆盖**。在调低音量前按每 100 帧的峰值超过 −45 dBFS 估算每条录音的首尾。只统计相邻录音间至少 2 秒的停顿，前后各扣除 200 毫秒，剩余 8 个区间共 26.29 秒。计算时间戳区间的并集覆盖了多少停顿。零覆盖仍可能有断句、漏句或局部偏移。

这是一位说话人的小样本。降低音量只测试电平变化，不能说明真实耳语、双耳音效或背景噪声下的表现。模型、端点和路由都可能变化。

## 21 条日语录音的结果

下表的费用取这一次对照请求的 `usage.cost`，单位为美元。时间轴一栏记录服务返回的原始数据，词数包含模型拆出的字和标点。

| OpenRouter 模型 ID | 编辑数 | CER | 时间轴 | 费用 |
| --- | ---: | ---: | --- | ---: |
| `qwen/qwen-audio-3.1-asr-flash-filetrans` | 15 | 4.49% | 无 | 0.000240 |
| `nvidia/nemotron-3.5-transcribe` | 20 | 5.99% | 整窗 1 段，词数组为空 | 0.001661 |
| `elevenlabs/scribe-v3` | 21 | 6.29% | 1 段，367 个词 | 0.005538 |
| `microsoft/mai-transcribe-2.5` | 24 | 7.19% | 13 段，365 个词 | 0.002778 |
| `openai/whisper-large-v3` | 24 | 7.19% | 30 段 | 0.000748 |
| `qwen/qwen3-asr-1.7b` | 25 | 7.49% | 4 段 | 0.000748 |
| `mistralai/voxtral-mini-transcribe-3-1` | 27 | 8.08% | 22 段 | 0.005775 |
| `mistralai/voxtral-small-transcribe-3-1` | 27 | 8.08% | 23 段 | 0.006600 |
| `qwen/qwen-audio-3.1-asr-flash` | 28 | 8.38% | 无 | 0.000289 |
| `cohere/transcribe-2` | 28 | 8.38% | 1 段，256 个词 | 0.002492 |
| `cohere/transcribe-2-nano` | 31 | 9.28% | 1 段，253 个词 | 0.000830 |

MAI 原始分段覆盖了 11.33 秒停顿，Qwen3 ASR 1.7B 覆盖了全部 26.29 秒。Whisper 和两种 Voxtral 的分段都没有覆盖这些区间。MAI 和 Scribe 的逐词结果也没有覆盖这些区间，按顺序拼接后正规化文字与各自的 `text` 一致。两种 Cohere 的词数组拼接文字与各自的 `text` 相差 8 个字符编辑。

相同 CER 隐藏了不同的错误。MAI 正确识别了「打ち水」，Whisper 写成「内水」。短答「いっいえ」被 MAI 写成「い、家」，Whisper 保留了否定含义。仅凭这批样本无法判定换默认模型会有收益。

## 同一模型指定不同提供商

对同一份 99.6875 秒录音固定日语、`verbose_json` 和 `segment`，仅更改[转写接口的提供商参数](https://openrouter.ai/docs/guides/overview/multimodal/stt)。下表每行一次成功响应。Together 初次连接中断后重试。Whisper 均为完整的 large-v3。

| 模型 | 请求限制 | CER | 原始分段数 | 覆盖停顿（秒） | 费用（美元） |
| --- | --- | ---: | ---: | ---: | ---: |
| Qwen3 ASR 1.7B | `only: deepinfra/us` | 7.49% | 23 | 0.64 | 0.000748 |
| Qwen3 ASR 1.7B | `only: primeintellect/bf16` | 7.49% | 4 | 26.29 | 0.000748 |
| Qwen3 ASR 1.7B | `order: deepinfra/us` | 7.49% | 23 | 0.64 | 0.000748 |
| Whisper large-v3 | `only: deepinfra/us` | 7.19% | 30 | 0 | 0.000748 |
| Whisper large-v3 | `only: together` | 7.19% | 23 | 0 | 0.002492 |
| Whisper large-v3 | `only: groq` | 7.49% | 27 | 17.13 | 0.003074 |

Qwen 的两次限定请求文字错误率相同，停顿期间的字幕覆盖却相差约 25.65 秒。优先 DeepInfra 且允许回退的一次结果也相近。Whisper 在限定 Groq 时覆盖了更多停顿。这些观测只说明本样本的时间轴差异，不能推断其他模型或录音的优劣。

表中是发出的路由要求。服务返回了 `X-Generation-Id`，响应未直接给出实际提供商，随后按编号查询也未得到记录。应用分别保存任务的路由策略和响应确认的提供商名称，后者缺失时留空。允许回退时只传 `order`，严格指定时只传 `only`。可在[真实服务测试](../ASR_TRANSLATION_LIVE_PROBE.md)中用 `VORTEX_LIVE_ASR_PROVIDER` 和 `VORTEX_LIVE_ASR_ALLOW_FALLBACKS` 复查。

## Qwen 3.1 的时间戳

分别对 Flash 和 Filetrans 调用 [OpenRouter 转写接口](https://openrouter.ai/docs/guides/overview/multimodal/stt)。每个模型各取得 13 个响应。

- 9 个成功响应仅有 `text` 和 `usage`。测试包括默认返回、显式 `json`、在 `json` 中传 `timestamp_granularities`、multipart 上传、`provider.options.alibaba.enable_words` 和说话人分离选项。Flash 使用 `speaker_diarization_enabled`，Filetrans 使用 `diarization_enabled`。无法从响应确认上游是否采纳这些选项。
- 3 个 `verbose_json` 请求均为 HTTP 400，分别是 JSON 上传指定 segment、JSON 上传不指定粒度和 multipart 上传不指定粒度。服务明确要求改用 `json`。
- 12 秒纯静音均返回 HTTP 400，错误为 `ASR_RESPONSE_HAVE_NO_WORDS`。同一输入中，MAI、Voxtral Mini、Scribe 和 Whisper 都没有返回非空对白，Qwen3 ASR 1.7B 有一次给出了「はい。」。

这些结果仅适用于此次 OpenRouter 路径。后续可复查[转写参数目录](https://openrouter.ai/api/v1/audio/transcriptions/models)，再用多句录音验证实际返回。

## MAI 接入验证

22 秒三句样本返回一个 0–22 秒的 segment。请求 `word` 后，三句落在约 1.44–4.26、8.44–10.26、17.22–18.58 秒。日语标点单独返回且起止相同。纯静音时词数组缺失，根文字与整窗段文字均为空。

使用[真实服务测试](../ASR_TRANSLATION_LIVE_PROBE.md)的 ASR-only 模式，将同一份 99.6875 秒对照录音分别放在 0 和 104.5 秒，补齐至 205 秒，覆盖 0–175 秒和 172–205 秒两个窗口。正式适配器返回日语，合并后共 52 条字幕，起止有效、顺序正常且没有重叠。两遍各 26 条，均与全部 21 个发声区间相交，均未覆盖上述 8 处停顿。跨接缝的句子只保留一次，时间为 172.574–174.919 秒。英文连接测试在首次 TLS 握手失败后单独重试通过。

## Voxtral 3.1 和 Scribe v3 接入验证

三款模型均通过仓库英文短音频的正式连接测试，并用与 MAI 相同的 205 秒日语音频跑通两个上传窗口。两个 Voxtral 使用独立的模型 ID 和同一个分段适配器，指定 `mistral/zdr`。Scribe 指定 `elevenlabs`，用 `words` 在本地断句。三次均关闭提供商回退。

| 模型 | 拼接后字幕数 | 接缝处首句起止（秒） | 两窗合计费用（美元） |
| --- | ---: | --- | ---: |
| Voxtral Mini 3.1 | 44 | 172.600–174.800 | 0.012133 |
| Voxtral Small 3.1 | 46 | 172.600–174.800 | 0.013867 |
| Scribe v3 | 52 | 172.640–174.900 | 0.011556 |

三份时间轴按顺序排列，无负时长、越界或重叠。两遍录音中全部 42 个发声区间都与字幕相交，16 个标记的停顿区间都未被字幕覆盖，接缝处的首句均只保留一次。这些检查不能保证文字无误。例如，接缝后一句的「打ち水」在两款 Voxtral 中都写成了「内水」，Scribe 此次识别正确。

Scribe 在日语中会返回 `jpn`，并可能单独给出零时长标点或汉字。适配器将语言正规化为 `ja`，将这些字符并入已有的前一词，保留时间范围。不使用整窗文字推算每句起止。Voxtral 未返回检测语言时保留本次明确选择的源语言。

本次主机验证覆盖请求、解析、断句和重叠拼接。没有连接 Android 设备，仍需按[真机验证记录](ANDROID_DEVICE_VALIDATION.md)用真实耳语检查字幕出现、消失、接缝和后台恢复。
