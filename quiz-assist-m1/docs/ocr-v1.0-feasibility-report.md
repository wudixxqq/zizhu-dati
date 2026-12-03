# OCR v1.0 优化方案可行性分析报告

> 评估基线：分支 `feature/optimization-v3.0`（题干匹配 v3.0 六项已落地，351 项单测全绿，双构建通过）。
> 被评估文档：`ocr_v1_0.md`（OCR 识别与页面解析专项优化方案，5 项）。
> 文档核心前提「绝对不改变下游匹配逻辑」与本分支现状兼容——全部优化点位于 OCR/解析/流程层，
> 与 v3.0 的匹配层改动正交，可叠加。
>
> 结论速览（实施状态：第一批项3/项5.3、第二批项1/项2、第三批项5.1/5.2/4.1 全部落地，
> 367 项单测全绿+双构建通过；项5.1 经夹具 A/B 实验数据驱动切换双线性；项4.2 按报告结论未实施）：
> | 项 | 内容 | 分级 | 优先级 | 工作量 |
> |---|---|---|---|---|
> | 3 | Skip 半帧 450ms 延迟重采自愈 | ✅ 可直接落地 | P0 | S |
> | 5.3 | debug_capture 按需/异步落盘 | ✅ 可直接落地（需调整保留策略） | P0 | S |
> | 1 | 首题题干动态顶部锚点 | ✅ 可落地（需补坐标字段） | P1 | M |
> | 2 | 几何阈值相对行高化 | ⚠️ 调整后实施（文档系数不复现现行为） | P1 | M |
> | 4.1 | 双列选项状态隔离 | ⚠️ 调整后实施（需真机样本佐证收益） | P2 | M |
> | 5.1 | ROI 双线性放大 | ⚠️ 需夹具 A/B 验证后再定 | P2 | S~M |
> | 5.2 | rec 下采样面积平均 | ⚠️ 需夹具回归护航，放最后 | P3 | M |
> | 4.2 | 跨行拼接英文空格保护 | ❌ 暂不具备价值（归一化剥空格，匹配零收益） | — | S |

---

## 一、逐项评估

### 优化项 1：首题题干动态顶部锚点（Top Cutoff）——✅ 可落地

**现状证据**：
- 会话状态字段集中在 [QuizFlowController.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/QuizFlowController.kt#L68-L90)（`isRunning/stats/resumeToken`，`start()` 重置），有现成的挂载点；
- Click 成功路径在 [QuizFlowController.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/QuizFlowController.kt#L386-L400)（确认选中后才翻页）——「首次有效点击后锁锚点」的文档要求可直接挂在此处；
- `RecognitionRegion`（OFF/EDIT/LOCK）与 `WindowMode`（小窗/分屏检测）均已存在，安全阀③（手动框选/窗口模式变更清锚点）有现成信号源；
- 过滤入口：[OcrScreenParser.parse](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/OcrScreenParser.kt) 排序后、拆分前过滤 `centerY < cutoffY`，改动面小。

**缺口（需先补的地基）**：
1. `OcrLine` 目前只有 `center + left`（v3.0 项1 加的），**没有 top/height**——锚点要记录「题干首行检测框最小 top」，需扩展 `OcrLine.top: Int?`（与 `left` 同一模式，PaddleOcrEngine/CaptureCoordinator 构造点补传，默认 null 不破坏现有测试）；
2. `ScreenSnapshot`（[FlowModels.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/model/FlowModels.kt#L24-L38)）**不携带题干坐标**——需加 `stemTopY: Int? = null`，由解析器在选定题干行时填入。

**收益**：高。直接消除状态栏/标题栏噪声混入题干首部（v3.0 项2 的标签剥离是文本层补救，本项是几何层根治），并减少导航碎片幻影选项（q90 类）。
**风险**：中低。误锚定切掉真题干 → 文档已给三条安全阀，全部可实现；节点路径（非 OCR）不受影响（stemTopY 为 null 即不启用）。
**验收**：新增单测（锚点学习/重置/放行全框回退）；`NavFragmentPhantomTest`、`PanelMaskTest`、fixture 回归不退化。

### 优化项 2：几何阈值相对行高化——⚠️ 调整后实施

**现状证据**（硬编码点全部核实）：
- 同行聚类 `center.y / 20`：[OcrScreenParser.parse](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/OcrScreenParser.kt) 排序比较器；
- 选项折行续行 `dy in 40..160`：OcrScreenParser 分支 4.5；
- 题干句中换行 `gap in 20..160`：[StemPostProcessor.isMidSentenceWrap](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/StemPostProcessor.kt)；
- 导航碎片带 `±45px`、翻页锚点 `±60px`：OcrScreenParser 分支 0 / nextCenter；
- 投影横区 `140..700`：[CaptureCoordinator.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/CaptureCoordinator.kt#L267-L275)（全屏坐标减裁剪偏移 dx）。

**关键问题——文档系数不复现现机行为**：现阈值全部在 1080p（行高≈40px）真机调定。按文档系数换算 medianH=40 时：
| 阈值 | 现值 | 文档系数×40 | 偏差 |
|---|---|---|---|
| 选项折行下限 | 40 | 0.7×40=28 | **-30%**（更激进，误并风险） |
| 选项折行上限 | 160 | 3.8×40=152 | -5% |
| 题干换行下限 | 20 | 0.4×40=16 | -20% |
| 导航碎片带 | 45 | 1.1×40=44 | ≈0 ✓ |
| 翻页锚点带 | 60 | 1.5×40=60 | 0 ✓ |
| 投影横区上限 | 700/1080=0.65 | 0.85 | **+31%**（扫描区大幅外扩，右侧噪声入框风险） |

**调整方案**：系数按「medianH=40 复现现值」反推——选项折行 `1.0..4.0`、题干换行 `0.5..4.0`、投影横区 `0.13..0.65`；导航两项照抄文档。medianH 兜底 40 时**行为逐位不变**，仅 720p/2K 屏获得自适应。这是本项零退化的前提。
**依赖**：`OcrLine.height`（与项1 的 top 一次加齐）；`StemPostProcessor.isMidSentenceWrap` 加默认参数保持公开签名兼容。
**收益**：中高（跨分辨率鲁棒性；当前单机型收益≈0，属投资性改动）。
**风险**：中。测试夹具大量用具体像素值构造坐标，需逐一核对。
**验收**：medianH=40 时全量单测与改动前逐位一致（等价性回归）；720p 合成帧新增用例证明相对化生效。

### 优化项 3：Skip 半帧延迟重采自愈——✅ 可直接落地（最高性价比）

**现状证据**：
- Skip 处理在 [QuizFlowController.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/QuizFlowController.kt#L317-L330)：统计→`onUnmatched`→autoPause，**无任何重试**；
- 同类机制已有成熟先例：Pause 渲染自愈（L253-L282，`ANSWER_MISS_RETRY 5×1.2s`，触发类别白名单在 [FlowPolicy](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/FlowPolicy.kt#L153-L170)）——本项就是把同一模式适配到 Skip，间隔 450ms、仅 1 次；
- 「半帧特征」三判据（题干<14字 / 尾部无结束符 / 选项<2）全部可从 ScreenSnapshot 纯函数判定，可单测。

**收益**：高。直接砍掉翻页淡入动画导致的误 Skip（文档核心痛点「翻页残帧误 Skip」），且 Skip 现行为是暂停等人工，多等 450ms 的代价几乎为零。
**风险**：低。保守语义不变（重采后仍 Skip 才落库）；与 v3.0 零命中反查救援叠加后进一步降 Skip。
**注意**：重采需防与翻页观察窗口（TURN_POLL）互相干扰——仅在非翻页过渡态触发。
**验收**：新增 SkipRetryTest（半帧判据/两次一致才 Skip/计数）；`HistoricalSkipRegressionTest` 全绿；DefenseCounters 新增「Skip 自愈重采/解开」两计数进报告第 10 节。

### 优化项 4：双列选项隔离 + 空格保护

**4.1 双列状态隔离——⚠️ 调整后实施**
- 现状：`lastOptionIdx/lastOptionY` 单跟踪器（OcrScreenParser 分支 4.5），同行双列时右列确实会覆盖左列续行锚点，问题真实存在；`splitEmbeddedOptionLabels` 已在处理横向并框，佐证双列版式有实机样本。
- 但：现有真机日志/夹具中**尚无「双列导致续行错并」的实锤案例**（q69 是并框而非双列）。建议先落地项1/项2，观察是否仍出现该形态，再决定是否投入（改动在解析主循环，回归面最大）。
- 若实施：按 x 分列维护 (lastIdx,lastY)，仅当同行检出 ≥2 个标签才启用，单列行为逐位不变。

**4.2 英文空格保护——❌ 暂不具备实施价值**
- 决定性事实：`TextNormalizer.normalizeBody` 两侧都剥空格（`filter { it.isLetterOrDigit() }`），「GB/T 3608」与「GB/T3608」归一化后完全相同——**匹配零收益**；
- 反而有微害：包含窃取防御用**原文**比较（`bo.text.trim() == raw`，2026-12-02 q22 误报修复的结论），拼接处凭空加空格会扰动原文口径。
- 结论：不做。若未来出现依赖空格的展示/防御问题再议。

### 优化项 5：图像缩放滤波升级 + 调试写盘解耦

**5.1 ROI 双线性放大——⚠️ 需夹具 A/B 验证后再定**
- 现状：[PpOcrCore.cropUpscale2x](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/ocr/ppocr/PpOcrCore.kt#L544-L559) 确为最近邻像素复制；`stretchContrastBand` 已存在（L756，私有，行带直识路径 L693 在用），可复用。
- 疑点：ROI 放大后走的是**完整 DB 检测**（非仅 rec）。DB 对锐利边缘的漏检是否真由锯齿引起并无实证——「笔画翻倍、概率回升」正是当初选最近邻的理由（K8 笔画保真）。双线性会模糊笔画端点，可能反而漏检。
- 建议：先在 `RowBandRecFallbackTest` + `PaddleOcrRealInferenceTest` 的 q7/q41/q63 ROI 夹具上做双线性 vs 最近邻对比实验，指标（恢复选项数/置信度均值）占优才切换。工作量小（S），但**不要盲从文档直接改**。

**5.2 rec 下采样面积平均——⚠️ 可实施但放最后**
- 现状：[recPreprocess](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/ocr/ppocr/PpOcrCore.kt#L411-L433) 已是单点双线性（同应矩阵采样），文档指出的走样问题（h>72 时细横杠断裂）在 2K 屏成立；当前主力机 1080p 行高≈40<72，**现机不触发**，属前瞻性改动。
- 风险：rec 是全链路最热的数值路径，任何采样语义变化都可能移动 CTC 置信度分布（minScore=0.30 边界），需全量 fixture 回归护航。
- 建议：实现为「仅当源框高 > imgH×1.5 时启用 2×2 平均」——现机路径逐位不变，天然零回归。

**5.3 debug_capture 按需落盘——✅ 可直接落地（需调整保留策略）**
- 现状：[CaptureCoordinator.kt](file:///e:/daima/zizhu-dati-main/quiz-assist-m1/app/src/main/java/com/local/quizassist/engine/CaptureCoordinator.kt#L104-L109) 每次截屏**同步** PNG(100) 全屏压缩，确为每帧 30~80ms 的实打实开销；
- 但文档「仅 Pause/Skip 时写」有个取证漏洞：**错点发生时的帧是 Click 帧**，事后复盘全靠 adb 拉 debug_capture.png（MainActivity L102 注释明示这是原图唯一入口）。若只在异常时写，错点帧会被下一帧覆盖丢失。
- 调整方案：① 移到 IO 协程异步写；② 触发条件 =「决策为 Pause/Skip **或** Click **或** 诊断开关开启」——等效于每帧都写但**不阻塞采集线程**，性能收益（30~80ms/帧响应提前）与取证能力兼得；若要更省 CPU，可加环形两帧缓存只保留最近两帧原图。
- 验收：帧间耗时日志对比；分享/取证流程不受影响（文件名与路径不变）。

---

## 二、分阶段实施计划

### 第一批（P0，直接落地）：项3 + 项5.3
| 任务 | 内容 | 验收标准 |
|---|---|---|
| 3a | FlowPolicy 增加 Skip 半帧判据（纯函数）+ 450ms×1 重采 | SkipRetryTest：半帧→重采解开；两次一致→正常 Skip；DefenseCounters +2 计数 |
| 5a | debug_capture 异步化 + 触发条件扩展（IO 协程） | 全量单测绿；真机翻页响应日志对比提前 ≥30ms |

### 第二批（P1）：项1 + 项2（地基合并做）
| 任务 | 内容 | 验收标准 |
|---|---|---|
| 1a | `OcrLine.top/height` + `ScreenSnapshot.stemTopY` 扩展（默认 null 零破坏） | 构造点全覆盖，旧测试不动 |
| 1b | 锚点学习/重置（start、RecognitionRegion、WindowMode 变更清锚）+ parse 入口过滤 + 放行回退 | TopCutoffTest 四场景；NavFragmentPhantomTest 绿 |
| 2a | medianH 计算 + 五处阈值相对化（**系数按 medianH=40 复现现值校准**） | 等价性回归：medianH=40 时 351 项逐位绿；720p 合成帧新用例证明自适应 |
| 2b | 投影横区 140..700 → cropW 比例（0.13..0.65 起步） | RowBandRecFallbackTest 绿 |

### 第三批（P2/P3，验证驱动）：项5.1 → 项5.2 → 项4.1　【已落地】
实测记录：5.1 A/B（RoiUpscaleAbTest）——q28 帧双线性找回最近邻完全漏检的「二」选项框
（12→14 框）、q41 +2 框、q7/q87 均分持平或更高 → 已切换默认；5.2 条件性 4 邻域平均
（srcH>72 才启用，现机 40px 行高逐位不变）；4.1 续行改全选项最近邻扫描（dy 优先、dx 决胜），
单列行为等价旧版，双列合成帧验证左右列续行各归各列。
| 任务 | 内容 | 验收标准 |
|---|---|---|
| 5.1 | 双线性 ROI 放大**夹具 A/B 实验**，占优才切换 | q7/q41/q63 ROI 夹具恢复数与置信度对比表 |
| 5.2 | recPreprocess 条件性 2×2 面积平均（h>72 才启用） | 现机路径逐位不变 + 2K 合成帧用例 |
| 4.1 | 双列 x 分列状态跟踪（仅同行≥2标签启用） | 需先有实机双列坏帧样本；单列行为逐位不变 |

### 不做项
- **4.2 空格保护**：归一化剥空格致匹配零收益，且扰动包含窃取防御的原文口径。

## 三、全局回归红线（每批必过）

1. 全量单测 100% 绿（当前基线 351 项，含 v3.0 新增 6 套件）；
2. `ocr_fixtures/` 九张实测帧回归（blur/small/tilt/q5_navclip/q6_tallpage/q7_navrow_lost/q28_pause/q41_clost/q87_frame）零退化；
3. 真机对照：顶部噪声干扰率、误 Skip 率、无效 Pause 率下降，**错点率=0**；
4. 项2 的等价性前提：medianH=40（现机）时所有几何判定与改前逐位一致。
