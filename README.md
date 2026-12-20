# LocalAiNotif for HyperOS · gkeyes 个人版

在 HyperOS 通知栏里汇总多条消息、提炼长通知、识别重要提醒。**默认在手机上处理通知**。你可以选用系统 MiMo 或自己下载的 MNN 模型。需要在线模型时，可以接入自己的 API，并单独决定哪些通知留在本机。

**[下载个人版 APK](https://github.com/gkeyes/LocalAiNotif-For-HyperOS/releases/latest)**　·　[安装与配置](#安装与配置)　·　[在线 API 与隐私](#在线-api-与隐私)　·　[提示词指南](docs/提示词调试.md)　·　[原作者项目](https://github.com/InternetBugs/LocalAiNotif-For-HyperOS)

## 分支特色

个人版沿用 InternetBugs 的通知栏交互。你可以选择本地模型，控制哪些通知允许在线处理，还能分别调整本地和在线模型的提示词。

| 使用场景 | 个人版怎么处理 | 设置入口 |
| --- | --- | --- |
| 选择本地模型 | 默认使用系统 MiMo，按需唤醒小米 AI 服务，空闲时不轮询。设备没有可用的 MiMo 时，可手动切换到 MNN | 本地模型 → 本地推理后端 |
| 普通消息优先在线，敏感消息留在本机 | 开启在线 API 后，默认只在本地处理识别出的验证码、取件码等。敏感识别可能遗漏。在线请求失败时会尝试所选本地模型 | 在线 API → 敏感通知仅本地处理 |
| 调整在线模型的回答 | 支持 OpenAI 兼容接口和 OpenCode。可选思考强度，测试时可查看请求与回答 | 在线 API → 思考强度 / 测试连接 |
| 分别定制本地和在线摘要 | 本地提示词精简，在线提示词更详细。两套各 6 项，可分别编辑、保存和还原 | 关于 → 提示词设置 |
| 补充小米名单内应用的摘要与概括 | 默认开启，可处理部分被系统跳过的普通通知，例如短信。关闭后仅跳过名单内应用的摘要与概括，其他应用不受影响 | 关于 → 总结小米名单内的应用 |
| 生成时只让文字笔画发光 | 选择「字面反光」，宽谱流光沿原文字形移动，字缘带微光。也可保留整行扫光 | 其他 → 摘要文字动效 |
| 与原版分开安装和升级 | 个人版有独立包名和签名，只检查本仓库的正式版更新。两版可共存，请只启用其中一个模块 | 关于 → 检查更新 |

**同一家店的两笔订单会怎样总结？** 默认提示词要求按订单分别写进度。下面是期望效果，具体措辞由模型决定。

> 原通知一　订单 WG7320，骑手已接单。
>
> 原通知二　订单 WG7319，商品已送达。
>
> 分组摘要　WG7320 骑手已接单，WG7319 已送达。

普通消息和持续运行的服务卡片混排时，模块会筛选参与摘要的消息，减少由服务状态刷新引起的重复生成。AI 仍可能误判，金额、时间和取件码请核对原文。

## 安装与配置

需要 **Root、支持 libxposed API 102 的 LSPosed 和 ARM64 设备**。主要适配环境为小米 15 的 HyperOS 4 / Android 17。APK 最低安装版本是 Android 14，其他系统能安装也可能缺少对应的通知栏或锁屏功能。

1. 到[个人版最新发布页](https://github.com/gkeyes/LocalAiNotif-For-HyperOS/releases/latest)，在 Assets 下载 `LocalAiNotif-v<版本号>.apk`。个人包名为 `io.github.gkeyes.localainotif`，同签名个人版可覆盖升级。安装前可[核对 APK 和签名](docs/个人发布签名.md)。原版和个人版可共存，**请只启用其中一个模块**。
2. 在 LSPosed 启用个人版，确认下方作用域，重启设备让系统进程加载模块。升级后可在「关于」查看激活状态和版本。
3. 打开首页「本地模型 → 本地推理后端」，按下面的情况选择。**MiMo 和 MNN 之间不会自动切换。**
4. 用新通知验证。想汇总同一应用的多条消息，检查「AI 摘要」是否开启。想缩短单条长消息，需要另开「AI 概括」，默认长度门槛为 80 字。

<details>
<summary>核对个人版 APK 的 6 个 LSPosed 作用域</summary>

| 作用域 | 用途 |
| --- | --- |
| 系统框架 `system` | 调度通知处理、分类和提醒 |
| 系统界面 `com.android.systemui` | 通知栏、锁屏和减少干扰界面 |
| 通知管理 `com.miui.notification` | 适配系统通知管理 |
| 设置 `com.android.settings` | 可选的系统设置入口 |
| 个人版模块 `io.github.gkeyes.localainotif` | 读取框架与激活状态 |
| 小米 AI 服务 `com.xiaomi.aiservice` | 使用系统 MiMo，取决于设备是否提供对应服务和模型 |

源码中的 [scope.list](META-INF/xposed/scope.list) 使用原始包名，构建个人版时由 [flavor_policy.py](tools/build/flavor_policy.py) 替换为个人包名。

</details>

### 怎么选模型

| 使用场景 | 建议配置 |
| --- | --- |
| 手机已有可用的系统模型 | 保持默认的「小米 MiMo（系统模型）」，检查系统模型状态。只安装了小米 AI 服务不代表已有可用模型 |
| 系统 MiMo 不可用，仍想离线处理 | 选择「MNN 本地模型」，进入「端侧模型」下载或导入模型。建议先用 Qwen3.5-2B |
| 想用在线模型 | 在首页「在线 API」配置并测试后手动启用。建议同时准备可用的本地模型，以便处理敏感通知和在线失败的任务 |

APK 不含模型权重。MNN 可选 Qwen3.5-0.8B（约 550 MB）、Qwen3.5-2B（约 1.27 GB）和 Qwen3-4B-Instruct-2507（约 2.47 GB）。支持 ModelScope、HF-Mirror、Hugging Face 和本地目录导入。

「MNN 硬件后端」只影响 MNN。建议先用「自动」。已验证的 Hexagon NPU 异常时会回退 CPU，冷却后重试。其他平台的 2B 和 0.8B 可尝试 Vulkan，4B 在自动模式下跳过 Vulkan。关闭「始终加载 AI 模型」可减少 MNN 常驻内存，但下次使用可能需要等待加载。

## 在线 API 与隐私

> [!IMPORTANT]
> 敏感识别依赖规则，可能漏判。**如果不接受任何真实通知发给服务商，请保持「启用在线 API」关闭。** 在线请求可能包含标题、正文、应用名和在线提示词，分类还可能包含包名与通知通道。服务商可能记录请求并计费。关闭开关无法撤回已发送的数据。

| 在线 API | 敏感通知仅本地处理 | 新通知如何处理 |
| --- | --- | --- |
| 关闭（默认） | 任意 | 只使用所选本地模型 |
| 开启 | 开启（默认） | 尝试识别验证码、取件码、支付及部分账户提醒。命中项留在本地，其余符合条件的任务优先在线 |
| 开启 | 关闭 | 需确认。符合条件的通知都可能发给服务商，包括敏感内容 |

**同一组里有验证码怎么办？** 分类可以逐条分流。如果分组摘要的输入里有一条命中敏感保护，整组摘要就在本地生成。即使本地模型不可用，也不会为了完成该任务把受保护的内容改发在线。生成失败时保留原通知。

### 接入自己的服务

1. 打开首页「在线 API」，先保存 HTTPS 地址，再填写服务商提供的模型名称和 API 密钥。支持 OpenAI 兼容的 Chat Completions 文本接口，可填服务根地址、以 `/v1` 结尾的地址或完整接口地址。
2. 点「测试连接」。它使用虚构通知和内置分类模板，展示请求、回答、耗时及服务商返回的思考内容。测试不读取真实通知或自定义模板，也不回退本地。**即使总开关关闭，手动测试也会联网，可能计费。**
3. 检查敏感保护，再开启「启用在线 API」。思考强度可选关闭、低、中、高，默认关闭。强度只影响在线请求，实际支持情况取决于服务商。

<details>
<summary>OpenCode 地址、超时回退和密钥管理</summary>

使用 OpenCode（`opencode.ai`）时，填写 `/inference` 或 `/inference/go` 会自动补全为 `/openai/v1/chat/completions`，`/openai/v1` 与 `/v1` 形式的根地址也会归一化。官方端点会带本应用自己的 User-Agent 和单个任务内稳定、随机的 `x-opencode-session`，并省略 `temperature` 等采样参数。其他地址保持通用逻辑。目前只实现 Chat Completions 文本接口，不使用 Responses、Gemini 或 Anthropic 协议，也不在线拉取模型目录，模型名请按服务商目录填写。

DeepSeek 地址使用 `thinking` 开关和 `low/high/max` 映射，MiniMax 地址使用 `thinking` 与 `reasoning_effort`，其他 OpenAI 兼容地址发送 `reasoning_effort`。服务商拒绝该字段时会去掉并重试一次。

分类和摘要可能分别计费。每次调用的在线时间预算为分类 3 秒、摘要或概括 8 秒。在线超时、限流、服务错误或结果未通过校验时，模块使用本地提示词和原始通知重新处理，分类尽量只补缺失项。连续三次网络或服务故障后暂停在线请求 60 秒。鉴权失败请先检查密钥。

仅允许 HTTPS，拒绝带凭据、查询参数或片段的地址和重定向。密钥由 Android Keystore 加密，密文保存在应用私有的不备份目录。更换主机或端口会清除旧密钥并暂停在线推理。单独关闭开关会保留配置，可另行删除密钥。

下载模型、检查更新和下载 APK 也会联网。

</details>

### 分别编辑两套提示词

进入「关于 → 提示词设置」，选择「本地」或「在线 API」。两个标签各有 6 项，覆盖长通知首次概括、压缩重试、2–3 条短组摘要、4 条及以上长组摘要、兼容单条摘要和批量分类。

- MNN 与系统 MiMo 共用本地模板。在线请求只发送在线模板，旧版自定义内容只保留在本地。
- 切换标签只决定编辑哪一套，不会启用在线推理。保存后对新请求生效，无需重启。还原只影响所选标签。
- 编辑时保留占位符，避免把密钥或私人信息写入在线模板。详见[提示词设置与示例](docs/提示词调试.md)。

## 通知栏里会发生什么

| 功能 | 默认状态 | 效果 |
| --- | --- | --- |
| AI 摘要 | 开 | 同一应用的多条通知折叠成组后，显示整组要点，展开可查看各条消息 |
| AI 概括 | 关 | 长通知先显示要点，点开可查看完整原文 |
| 重要通知 | 开 | 将模型判定为重要的消息集中展示 |
| 噪音过滤 | 关 | 将推广通知收纳到单独区域。关闭后仍有效的已收纳通知会静默恢复 |
| 减少干扰 | 关 | 配合系统勿扰，允许识别出的重要通知补发提醒。无法分类时按系统勿扰规则处理 |

<details>
<summary>查看通知栏、减少干扰和设置页示意图</summary>

以下为原项目的功能示意图。个人版新增的在线 API、提示词和动效选项以实际界面为准。

<p align="center">
  <img src="docs/images/demo-summary-priority.png" alt="AI 摘要、AI 概括与重要通知专区示例" width="100%">
</p>

<p align="center">
  <img src="docs/images/demo-noise-filter.png" alt="噪音过滤与推广通知收纳示例" width="100%">
</p>

<p align="center">
  <img src="docs/images/demo-reduce-interruptions.png" alt="减少干扰模式多入口融合示例" width="100%">
</p>

<p align="center">
  <img src="docs/images/demo-settings-hyperos.png" alt="HyperOS 原生设置页与本地模型管理示例" width="100%">
</p>

</details>

## 与原项目的关系

个人版从 [InternetBugs/LocalAiNotif-For-HyperOS](https://github.com/InternetBugs/LocalAiNotif-For-HyperOS) 分出，使用独立包名、签名和更新渠道。版本号的第四段是个人版修订号。应用内检查更新指向本仓库，具体变化请看[发布记录](https://github.com/gkeyes/LocalAiNotif-For-HyperOS/releases)。

[个人版 v2.3.1.15](https://github.com/gkeyes/LocalAiNotif-For-HyperOS/releases/tag/v2.3.1.15) 在 2.3.1 基础上选取了上游后续版本的部分改动。其中包括按设备和来源应用隔离 MiLink 摘要、核对验证码用途和物流时间、修复模型续传与替换、改进 NPU 恢复及减少干扰状态同步。上游 2.3.5 的多语言设置界面、LSPosed 热重载、小米 15S Pro F1 和小米 18 系列专项适配尚未移植到此版本。

### 主分支 2.3.1.16 的变化

本次对照[上游 8a27721](https://github.com/InternetBugs/LocalAiNotif-For-HyperOS/commit/8a27721) 选取了以下改动。

- **通知栏与锁屏**。修复下拉过程中切换控制中心或中断手势后，通知仍然隐藏的问题。调整锁屏通知、指纹区和 HyperMusicCover 的布局。如果其他模块也接管锁屏，可在「减少干扰」下开启「关闭锁屏修改」，重启系统界面后生效。
- **摘要语言**。内置提示词会核对摘要和原文使用的文字系统，并检查日语、韩语通知中的时间等信息。该校验无法区分英语和西班牙语等使用同一套字母的语言。自定义提示词仍可指定翻译，验证码与物流事实校验继续生效。
- **小米 18 系列**。仅为高通机型的系统 MiMo 内置分类增加示例，并兼容精简的营销分类结果。在线 API 和自定义分类模板沿用原有规则。
- **诊断与日志**。在「关于 → 诊断与日志」查看、复制诊断信息，按需导出日志。

本次未引入小米 15S Pro F1、LSPosed 热重载、多语言设置界面和上游新版设置页。小米 18 系列的适配范围限于分类，尚未在该系列真机上验证。

## 常见问题

**测试连接成功，为什么通知没有摘要？** 测试只检查在线服务。先到「关于」确认模块已激活，再检查相应功能开关、通知长度和应用名单。在线设置只对符合条件的新任务生效。若消息命中敏感保护，还需确认所选本地模型可用。

**没有可用的本地模型，还能用在线 API 吗？** 可以。允许外发的任务仍可在线处理，但在线失败时无法回退，受保护的任务也无法在本地完成。

**如何恢复原来的显示效果？** 在「其他 → 摘要文字动效」选「默认扫光」。配色由「其他 → 光效风格」单独控制，可选「超级小爱流光」或「星云极光」。

## 性能与开发

<details>
<summary>查看上游小米 15 实测数据及 Hexagon 兼容说明</summary>

以下数据供选择模型时参考，未在个人版 v2.3.1.15 上重新测量。在线服务和系统 MiMo 不适用此表。

| 模型（MNN INT4） | 下载大小 | 推理后端 | 进程峰值 RSS | 短通知摘要耗时 |
|---|---:|---|---:|---:|
| **Qwen3.5-2B（推荐）** | 约 1.27 GB | Hexagon NPU（模型主体与贪心采样） | 593.5 MiB | 408 毫秒 |
| **Qwen3.5-2B** | 同一份模型 | Vulkan GPU | 2,208 MiB | 2.72 秒 |
| **Qwen3.5-2B** | 同一份模型 | CPU | 1,725 MiB | 0.73 秒 |
| **Qwen3.5-0.8B（可选）** | 约 550 MB | Hexagon NPU + CPU | 299 MiB | 0.99 秒 |
| **Qwen3.5-0.8B** | 同一份模型 | Vulkan GPU | 1,020 MiB | 0.68 秒 |
| **Qwen3.5-0.8B** | 同一份模型 | CPU | 924 MiB | 0.36 秒 |

> 数据来自小米 15（骁龙 8 至尊版 `SM8750`）。2B Hexagon 测了八次，其余组合各测三次，表中均取中位数。内存为加载模型、生成摘要和分类期间的进程峰值 RSS。摘要耗时从模型就绪后开始，使用同一条会议通知。2B Hexagon 与 Vulkan 使用加载模块推理库的独立测试进程，CPU 和 0.8B 混合 NPU 使用模块的 `:inference` 进程。

在 HyperOS 4.0.4.0 上，用同一份 2B 模型做了八组对照。两版的模型主体均在 Hexagon 上运行，每组交替安排 CPU 采样版和 NPU 采样版的先后顺序，每次从新进程启动并关闭逐算子跟踪。短通知摘要中位耗时从 **416.5 毫秒**降至 **408 毫秒**，NPU 采样在八组中有六组更快。进程峰值 RSS 从 **587.9 MiB** 升至 **593.5 MiB**。两版在全部测试中生成的摘要和分类结果逐 token 一致。

NPU 采样版加载模型（含首次探测）的中位耗时为 **1.65 秒**。会议通知输入 46 个 token，预填充中位耗时为 **62 毫秒**，解码中位速度为 **34.9 token/s**。八次摘要耗时为 **394–420 毫秒**。摘要完成后，进程 RSS 中位数为 **279.3 MiB**，两版按缓冲区去重的共享 DMA 均为 **1.07 GiB**。RSS 与共享 DMA 可能重叠，不能相加计算峰值。

推荐的 2B 下载固定到官方 C4 融合版本。选择 Hexagon 时，NPU 运行 Transformer，并从词表分数中选出下一个 token。CPU 负责分词、读取 token 编号和调度。导入相同的官方模型图也可启用这条路径。0.8B 继续使用原有的 NPU 与 CPU 混合推理。两款模型都支持手动选择 Vulkan 或 CPU，各后端共用同一份权重。

引擎通过 FastRPC 查询高通 DSP 的实际架构并加载匹配的算子库，设备需具备 FP16 HMX 并允许应用访问 CDSP。

| Hexagon DSP 架构 | 对应常见高通骁龙 SoC（供参考） | 说明 |
|---|---|---|
| **`v73`** | 骁龙 8 Gen 2（`SM8550`）、骁龙 8s Gen 3（`SM8635`）、骁龙 7+ Gen 3（`SM7675`）、骁龙 8s Gen 4（`SM8735`） | **目前可能无法使用 NPU**：虽已内置算子库，但上游 MNN `< v79` 解码路径存在兼容问题且未通过实机验证，默认 `自动` 模式跳过并改走 Vulkan GPU / CPU；仅建议尝鲜时手动选 `Hexagon NPU` 测试（带超时自动熔断回退） |
| **`v75`** | 骁龙 8 Gen 3（`SM8650`） | 自动模式优先尝试 Hexagon，并检查模型实际输出。小米 14 上使用 Qwen3.5-2B 在 Hexagon 完成通知分类、分组摘要和单条概括。 |
| **`v79`** | 骁龙 8 至尊版（`SM8750`） | 自动模式优先尝试 Hexagon。小米 15 已验证 0.8B 混合推理。单独跟踪一条 2B 摘要，24 层 Transformer 均在 Hexagon 上执行，13 次贪心采样均执行了 DSP 指令 `TOPKV2_K1_FP16`。 |
| **`v81`** | 第五代骁龙 8 至尊版（`SM8850`）、第五代骁龙 8（`SM8845`） | 已编译并核对 ELF，默认 `自动` 启用（首次加载执行短文本探活与超时熔断保护） |
| **`v83` / `v85`** | 新一代 / 后续高通骁龙旗舰平台（Hexagon SDK 6.7 目标，面向搭载 `v83 / v85` cDSP 的 `SM8950` 等后续机型） | 已预编译并核对 ELF，实际覆盖取决于芯片与 ROM（带探活与超时熔断保护） |

> 架构号以设备 FastRPC 返回值为准。`自动` 模式在 `v75` 和 `v79` 及以上架构优先尝试 Hexagon NPU。`v73` 可在首页「本地模型 › MNN 硬件后端」手动选择 `Hexagon NPU`。

</details>

<details>
<summary>从源码构建个人版及运行测试</summary>

项目使用 Java 17、Android 原生 View 与 C++17 JNI，通过 [build.sh](build.sh) 构建。需要 Android SDK 36、Build Tools 35.0.0、NDK 28.2.13676358、CMake、Ninja、Python 3 和 MNN 源码。依赖版本与构建参数见[个人版工作流](.github/workflows/mimo-release.yml)。

```bash
# 构建个人包名的未签名 APK，安装前需自行签名
APPLICATION_ID=io.github.gkeyes.localainotif MIMO_ONLY=0 \
  UNSIGNED_ONLY=1 BUILD_TYPE=release bash build.sh

# 运行 Python 和 Java 契约测试
python3 -B -m unittest discover -s tests
ANDROID_JAR="$ANDROID_SDK_ROOT/platforms/android-36/android.jar" \
  JSON_JAR=/path/to/json-20250517.jar bash tests/run_inference_provider_contract_test.sh
```

在线客户端和路由测试使用模拟连接，无需真实密钥。未指定 JVM 版 `org.json` 时会跳过这两组测试。自行签名的 APK 无法覆盖个人正式版。构建和签名流程见[个人发布签名](docs/个人发布签名.md)。[首版架构设计](docs/设计.md)保留了早期方案，当前功能和默认值以本页及对应版本的源码为准。

</details>

## 致谢与许可

感谢 [InternetBugs](https://github.com/InternetBugs/LocalAiNotif-For-HyperOS) 的原项目、[MNN](https://github.com/alibaba/MNN)、[Qwen](https://huggingface.co/Qwen)、[LSPosed / libxposed](https://github.com/LSPosed/LSPosed) 和早期通知分组方案 HyperAiNotificationCloud。在线接口的 HTTPS 地址和请求设计参考了 [An8andex 的实现](https://github.com/An8andex/LocalAiNotif-For-HyperOS/tree/51f7f28dc11027a173cf89e680278275596aec27)。

本项目采用 [GNU General Public License v3.0 (GPL-3.0)](LICENSE) 协议开源。
