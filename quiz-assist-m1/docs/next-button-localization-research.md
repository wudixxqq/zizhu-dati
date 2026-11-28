# 「下一题按钮未识别」根因分析与开源方案调研

> 日期：2026-11-28
> 背景：迁移 PaddleOCR 后真机两次复现翻页按钮定位失败（BUTTON_NOT_FOUND）：
> ① 第 6 题高页面（已修复：碎片合并阈值按 maxH 计算）；② 第 7 题（当前问题，本文分析）。
> 本文档 = 根因分析 + GitHub 成熟方案调研 + 5 个可落地优化方向。

---

## 一、根因分析（真机证据 + 四维度）

### 1.1 失败链路复盘（run_log 09:21:51~54 + debug_capture.png 探针复现）

```
选项点击成功 → 选中校验通过 → 翻页：快照无「下一题」坐标
→ 重采 2 帧（09:21:52 / 09:21:54）OCR 均成功（题干/选项齐全）
→ 按钮行输出：题@331,1452 | 提交试卷@546,1452 | 题@844,1452
→ 「下一」二字整体未被检测 → matchNextButton 不命中 → BUTTON_NOT_FOUND
```

对失败帧按钮区做像素统计：按钮底色 `(10,185,245)` 亮青、文字纯白 `(255,255,255)`，
肉眼看完全清晰（见探针截图），**渲染正常、未禁用、未遮挡**——纯检测层漏检。

### 1.2 四维度归因

| 维度 | 判定 | 证据与结论 |
|---|---|---|
| **元素定位策略** | ★主因 | 当前翻页坐标唯一依赖「DB 检测框 → rec → 文本匹配『下一』」。DB 对**白字+高亮青底**低对比文本召回不足：青色亮度 ≈0.62（vs 白字 1.0），归一化后像素得分低于 `thresh=0.2` 的笔画（「一」单横、「上/下」稀疏）成片消失，只剩笔画密的「题」。橙底「提交试卷」对比高 → 三帧全部 score 1.00。**单通道定位 = 单点故障**，无颜色/模板/几何布局兜底 |
| **页面渲染时机** | 排除（本帧） | 两次重采 + 原帧共 3 帧按钮行输出一致（y=1452），页面已稳定；非动画/加载中。但历史上存在转场中间帧被采集的情况（见 1.3） |
| **动态加载机制** | 次因 | 题干/选项行数动态变化 → **按钮行 y 在 1281~1635 漂移**。不同 y 位置对应不同背景（卡片白底/页面灰底），DB 敏感度不同：同一按钮在 y=1281 能检出「下一」+「题」，在 y=1452 只剩「题」。定位策略若假设「固定位置」会挂；若「每帧全图盲检」则受漂移放大影响 |
| **元素属性变化** | 需防御 | 按钮文本可能变体（繁体「下一題」、末题无「下一题」/变「查看解析」）、主题切换（深色模式白底黑字）、禁用置灰。现有 `TraditionalSimplified` 已覆盖简繁；末题/禁用态目前会走 BUTTON_NOT_FOUND 暂停（保守正确，但可提示更精确） |

### 1.3 已修复的第一种模式（对照参考）

第 6 题失败帧：「下一」被检出但拆成 `下[755-787,h25]` + `题[813-869,h48]`（「一」漏检），
碎片间隙 26px > 旧合并阈值 0.6×minH=15px → 未合并。修复：阈值改按 maxH（0.6×48=28.8px）。
回归夹具 `q6_tallpage.argb.gz` + 测试「真机失败帧-高页面下一题按钮可翻页」。

**两种模式共同本质：DB 检测通道对低对比/细笔画文本的召回不足，且系统只有这一个通道。**

---

## 二、GitHub 成熟开源方案调研（结构化）

### 2.1 图像识别定位类

| 项目 | 核心机制 | 适用场景 | 优势 | 注意事项 |
|---|---|---|---|---|
| **Airtest**（[AirtestProject/Airtest](https://github.com/AirtestProject/Airtest)，网易开源） | 模板匹配为主通道：`TemplateMatching`/`MultiScaleTemplateMatching`/KAZE/BRISK/AKAZE/ORB 特征匹配（见 [airtest.core.cv 源码](https://airtest.readthedocs.io/en/latest/_modules/airtest/core/cv.html)） | 游戏/App 无控件树界面的按钮定位——**与本项目场景同构** | ① `record_pos` 记录上次成功位置的**分辨率百分比**，下帧优先在该 ROI 搜索（快且稳）；② `resolution` 自动跨分辨率缩放模板；③ `rgb=True` 强制彩色匹配可区分「红删除按钮 vs 灰删除按钮」——正对应我们「青底按钮 vs 橙底按钮」；④ 阈值/多尺度可调 | 纯模板匹配对**文字内容变化**不敏感（「下一题」不变则最稳）；深色主题需第二套模板；单帧全图多尺度匹配在手机上偏慢，务必配 ROI 先验 |
| **bot-vision-suite / image-finder 类**（[PyPI](https://pypi.org/project/bot-vision-suite/1.0.7/)） | 自动 0.8x~1.2x 多尺度搜索 + 分辨率无关 + `specific` 局部显著性 | 屏幕小图标/按钮 | 多尺度自动化、无需手调 | NMS 去重防同一按钮多尺度重复命中 |
| **win-computer-use**（[PyPI](https://pypi.org/project/win-computer-use/)） | OpenCV 模板匹配 + **NMS 去重** + OCR 双通道 | 桌面自动化 | 印证「模板+OCR 双通道」是通用范式 | — |

### 2.2 OCR 检测调优类（直接对症）

| 方案 | 出处 | 具体参数/做法 | 适用场景 | 注意事项 |
|---|---|---|---|---|
| **PaddleOCR 官方「漏检怎么办」** | [文本检测模块文档 FAQ](http://www.paddleocr.ai/main/version3.x/module_usage/text_detection.html) | ① 降 `thresh`（0.3→0.2 甚至更低）；② 升 `unclip_ratio`（→2.0）；③ 升 `limit_side_len`（→1216）；④ `det_db_score_mode="slow"`（按多边形区域算分，替代快速矩形算分——**细笔画小字号建议 slow**）；⑤ `use_dilation=True`（对概率图做膨胀后再连通域，救断裂文本） | 与我们完全同源（同一模型族）；官方明确此组参数针对「框不准/漏检」 | 全局降 thresh 会引入噪声框 → **建议只对按钮 ROI 做二次检测**（局部降参），不动全局 |
| **PaddleOCR rec-only** | 同上文档 + [快速开始](http://www.paddleocr.ai/main/version2.x/ppocr/quick_start.html)（`ocr(img, det=False)`、`--det false`） | 跳过检测、直接识别裁剪区域 | **ROI 已知时的兜底通道**：按钮位置可由锚点几何时，裁剪直接 rec，绕开 DB 漏检 | 区域必须保守估计，空/错区域会识别出无关文字 → 需文本+置信度双门槛 |
| **CLAHE 对比度增强预处理** | [yuppautomator 实践](http://raw.githubusercontent.com/Shivamchauhan29/yuppautomator/refs/heads/main/README.md)（截图→灰度→CLAHE→OCR）；PaddleOCR FAQ 亦建议滤波/增强 | `cv2.createCLAHE()` 自适应直方图均衡 | **白字亮青底这类低对比正是 CLAHE 的目标场景**；对按钮区增强后重跑 det 召回率高 | 全局增强可能放大 JPEG 噪声 → 仅对失败帧/ROI 二次处理；纯 Kotlin 实现约 60 行（分块直方图+线性映射） |
| **PaddleOCR 分片识别 slice** | [快速开始](http://www.paddleocr.ai/main/version2.x/ppocr/quick_start.html)（`horizontal_stride/vertical_stride/merge_x_thres`） | 大图切片检测再合并坐标 | 高分辨率长页面 | 本项目已用 limit_side_len 缩放，暂不需要 |

### 2.3 等待/重试策略类

| 方案 | 出处 | 机制 | 适用场景 | 注意事项 |
|---|---|---|---|---|
| **uiautomator2 隐式等待** | [openatx/uiautomator2](https://github.com/openatx/uiautomator2)（`implicitly_wait`、`wait(timeout)`/`get()`、`exists`） | 元素查找内建「轮询直到超时」，而非「试 N 次固定间隔」 | 转场/异步加载导致的瞬时找不到 | 我们重采 2 帧是定次定距；应改为**总时限轮询**（1.5s / 400ms 间隔）+ 两帧一致才算稳定 |
| **Maestro / maestro-mobile** | [mobile-dev-inc/maestro](https://github.com/mobile-dev-inc/maestro) | `visible()`/`waitForAnimationToEnd` 显式等待动画结束再断言 | 动画中间帧误采 | 依赖控件树，本项目 WebView 场景用不了其定位，但**等待理念可抄** |

### 2.4 视觉大模型定位类（Vision-only GUI Agent）

| 方案 | 出处 | 机制 | 适用场景 | 注意事项 |
|---|---|---|---|---|
| **Midscene.js**（15k+ stars，MIT） | [web-infra-dev/midscene](https://midscenejs.com/) | VLM 按自然语言「下一题按钮」直接输出 bbox | Web/桌面调试期快速验证定位逻辑 | **需联网调用 VLM**——违反本项目「无 INTERNET/数据不出机」硬约束，不可用于生产；可作为离线对照实验 |
| **UGround / Mobile-Agent (GUI-Owl)** | [UGround](https://osu-nlp-group.github.io/UGround/)、[X-PLUG/MobileAgent](https://github.com/X-PLUG/MobileAgent) | 视觉 grounding 模型端到端输出像素坐标 | 学术 SOTA、复杂页面 | 模型 2B+、端侧时延秒级、APK 数百 MB——不适用，但其**「相对坐标动作空间」**思想可借鉴到按钮先验 |

### 2.5 结论：哪些思路可直接搬进本项目

1. **多通道定位**（Airtest 范式）：文本通道（现状）之外补 颜色/模板/几何 通道，任一命中即可。
2. **ROI 先验 + 局部精检**（Airtest record_pos + PaddleOCR 局部调参）：按钮区固定出现在「提交试卷」同行右侧，二次检测只搜该 ROI。
3. **det 失败走 rec-only**（PaddleOCR 官方能力）：锚点几何确定区域后跳过 DB。
4. **低对比先增强再检**（CLAHE 实践）：ROI 增强图重跑 det，专治白字青底。
5. **轮询等待替代定次重采**（uiautomator2）：总时限 + 两帧一致。

---

## 三、可落地优化方向（5 项，按推荐顺序）

### 方向 1：按钮区 ROI rec-only 兜底 ★推荐首选（改动小、命中当前根因）

**思路**：`OcrScreenParser.parse` 已强制「下一题必须与 上一题/提交试卷 同行」。当锚点在行上但匹配不到「下一」文本时，不再放弃，而是把锚点右侧区域（`submitX+80 .. min(submitX+380, screenW)`，`anchorY±60`）裁剪，**跳过 DB 直接跑 rec**（PaddleOCR `det=false` 官方用法），文本含「下一」或「题」且 score≥0.5 → 用该区域中心作为翻页坐标。

**实现落点**：
- `PaddleOcrEngine`：新增 `suspend fun recognizeRegion(argb, w, h, rect): Pair<String, Float>?`（复用 `PpOcrCore.recPreprocess` 恒等四边形 + rec 会话 + `ctcDecode`，约 30 行）
- `CaptureCoordinator`/`QuizFlowController.turnPage`：快照缺按钮时调用一次（区域来源：`OcrScreenParser` 需把锚点行的框范围透出，可加 `ScreenSnapshot.navRowBounds`）

**优势**：完全绕开 DB 低对比漏检；rec 对完整按钮区域的识别极稳（nav_crop 夹具已证明全分辨率下「下一题」score 0.99+）；时延 +1 次 rec ≈ +50ms。
**注意**：区域估计必须保守（文本+置信度双门槛）；点击坐标取区域中心可能偏右半按钮——按钮宽约 150px，区域中心即按钮中心附近，可再按识别文本长度比例修正。

### 方向 2：低对比 ROI 二次检测（CLAHE 增强）

**思路**：rec-only 仍失败或想要完整框时，对按钮候选行 ROI 做 CLAHE/直方图均衡后**重跑 det+rec**（PaddleOCR FAQ 的图像增强建议 + yuppautomator 实践）。

**实现落点**：`PpOcrCore` 加 `enhanceContrast(argb, rect)`（纯 Kotlin：分块直方图均衡或简化 CLAHE，约 60 行）；引擎在「主检测无按钮」时对底部 40% 区域增强重检一次。
**优势**：治根（低对比本身），能恢复「上一题」等其它按钮的完整识别。
**注意**：只对失败帧触发（正常路径零开销）；增强图阈值可临时降到 thresh 0.15/boxThresh 0.3（官方漏检参数组），**不动全局默认**。

### 方向 3：按钮模板匹配通道（Airtest 核心范式）

**思路**：assets 预置「下一题」按钮模板（从真机成功帧自动裁剪生成，含 record_pos 式**百分比位置先验**），主检测失败时在底部 ROI 多尺度（0.8~1.2）灰度 NCC 匹配（TM_COOEFF_NORMED 等价实现），阈值 0.7；彩色模式（rgb=True 思想）区分青/橙按钮。

**实现落点**：新文件 `ocr/ppocr/TemplateMatcher.kt`（纯 Kotlin 积分图加速 NCC，ROI 约 400×120 时 <100ms）；模板自学习：首次方向 1/2 成功识别按钮时，把该框像素存 `filesDir/nav_templates/next_*.png`（Airtest「IDE 截图生成模板」的运行时版）。
**优势**：对 OCR 全链路故障免疫（纯像素通道）；位置先验使搜索又快又稳。
**注意**：主题/深色模式变化需第二套模板或降阈值；模板随分辨率走百分比坐标（Airtest resolution 机制），不可存死像素值。

### 方向 4：官方漏检参数组（局部生效）

**思路**：把 PaddleOCR FAQ「漏检怎么办」的参数组做成引擎的**降级档位**：`det_db_score_mode=slow`（连通域得分按多边形掩码算而非矩形——细笔画小框不再被矩形平均稀释）、`use_dilation=True`（概率图膨胀救断裂文本）、ROI 场景 `thresh 0.2→0.15`、`unclip 1.4→2.0`。

**实现落点**：`DetParams` 增加 `scoreModeSlow: Boolean`、`useDilation: Boolean`（`dbPostProcess` 内实现膨胀：连通域前先对二值图做 3×3 形态学膨胀，约 15 行；slow 得分：框内按掩码像素均值——我们本来就是连通域均值，等价已实现）；`PaddleOcrEngine` 在「主档无按钮」时用降级档重跑一次 det。
**优势**：官方背书、改动最小、专治本项目两类已见根因。
**注意**：全局降 thresh 会把状态栏图标/装饰线变成框 → 降级档结果只用于按钮行判定，不进业务解析。

### 方向 5：等待策略升级（uiautomator2 隐式等待范式）

**思路**：`QuizFlowController.turnPage` 的「重采 2 帧」改为**总时限轮询**：1500ms 内每 400ms 重采一次，且要求**相邻两帧按钮坐标一致**才派发点击（两帧一致 = 页面稳定，防转场中间帧）；全部超时才报 BUTTON_NOT_FOUND，并在提示中区分「页面已到末题」（识别到「查看解析/结果」类文本）与「定位失败」。

**实现落点**：`QuizFlowController.kt` turnPage 重采循环（现 line ~474-506）。
**优势**：消除渲染时机类偶发失败；提示更精确。
**注意**：轮询期间保持「不补点」原则不变（防跳题）。

---

## 四、组合建议

- **已落地（2026-11-28）**：✅ 方向 1（ROI rec-only 兜底）+ ✅ 方向 5（等待策略升级）
  - 方向 1 实现于 `PpOcrCore.recognize` 尾部 + `navRoiFallback()`：主检测无「下一」关键词时，
    取「提交试卷」框右侧 360px 行高 ROI 跳过 DB 直接 rec（文本含「题/next」、不含「上一」、
    score≥0.5 三道门槛；只读出碎片时按几何位置合成「下一题」）。
    真机 q7 失败帧验证：兜底直识实际读出 `下一题 score=1.00`，坐标 (844,1452) 落在按钮内。
  - 方向 5 实现于 `QuizFlowController.turnPage`：定次重采 2 帧 → `NAV_WAIT_TIMEOUT_MS=1500ms`
    内轮询（间隔 400ms），且**相邻两帧坐标一致**才派发点击（防转场中间帧）。
  - 回归：夹具 `q7_navrow_lost.argb.gz` + 测试「真机q7失败帧-ROI兜底恢复下一题按钮」
    「ROI兜底不误触发-按钮正常识别时不追加」；全量 157 测试 0 失败。
- **待落地**：方向 2（CLAHE 增强二次检测）、方向 3（模板匹配通道）、方向 4（官方漏检参数降级档，
  可顺带恢复「上一题」的完整识别）。
- 每个方向落地时按现有惯例：真机失败帧固化为测试夹具 + JVM 回归 + 真机探针复测。
