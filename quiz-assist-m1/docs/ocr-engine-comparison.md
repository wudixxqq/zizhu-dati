# OCR 引擎选型评估

> **状态更新（2026-11-27）**：本文的「双引擎」结论已被后续决策取代——项目已**整体迁移**到
> PaddleOCR PP-OCRv6 tiny（Mobile/Slim 轻量线，官方 ONNX + ONNX Runtime，纯 Kotlin 后处理替代 OpenCV）。
> 迁移范围、调优过程与全场景验证见 [ocr-paddle-migration-report.md](ocr-paddle-migration-report.md)。
> 本文实测数据继续作为清洗/解析管线的回归依据保留。

> 结论先行：**保留 Google ML Kit 作为默认引擎**，并接入 PaddleOCR (PP-OCRv6 tiny) 作为可选增强引擎。
> 依据是本机真机实测 + 第三方真机基准数据，而非偏好判断。

---

## 一、场景定义

本程序的 OCR 需求非常特殊，决定了选型标准：

| 维度 | 本场景的要求 |
|---|---|
| 文本类型 | 简体中文题干 + 选项；选项常含数字/字母混排（`1-2秒`、`30：2`、`40`） |
| 目标精度 | **不是全文转写**，而是「找到某个选项文字的坐标」。错一个字就点错按钮 |
| 坐标要求 | 必须有每个文字块的**像素坐标**（用于手势点击） |
| 运行环境 | 普通用户手机，**免 Root**，端侧离线，不能上传截图 |
| 实时性 | 每题一次识别，可接受 200~1500ms |
| 体积 | APK 体积敏感（用户自行安装） |
| 引擎无关性 | 匹配引擎只认**文字**不认字母 → 引擎标签识别错误不致命，但**文字识别错误致命** |

---

## 二、候选引擎对比

### 2.1 综合对比表

| 引擎 | 中文准确率 | 速度(中位) | APK 增量 | 离线 | 坐标 | 集成难度 | 备注 |
|---|---|---|---|---|---|---|---|
| **ML Kit 16.0.1** | 真实界面 **13/20 行** | **~250~520ms** | **19.4 MiB** | ✅ 捆绑模型 | ✅ element 框 | 极低 | Google 闭源 |
| **PP-OCRv6 tiny** | 真实界面 **20/20 行** | ~750ms | 52.8 MiB | ✅ ONNX | ✅ 四边形框 | 中 | 官方 Android SDK |
| PP-OCRv5 mobile | 20/20 | ~2148ms | 65.3 MiB | ✅ | ✅ | 中 | 偏慢 |
| PP-OCRv6 small | 20/20 | ~2850ms | 72.6 MiB | ✅ | ✅ | 中 | 更慢更大 |
| Tesseract 5.x | 中低（中文需调参） | ~2300ms(PC) | ~50MB | ✅ | ✅ | 中 | 实测中文逐字空格 |
| 云端 OCR(百度/腾讯) | 高 | 300~800ms(网络) | 极小 | ❌ 需联网 | ✅ | 低 | **违反离线/数据本地化约束** |

### 2.2 数据来源

**第三方真机基准**：[wukong/ocr-v6-comparison](https://github.com/linkecoding/wukong/blob/main/docs/ocr-v6-comparison.md)
Pixel 6 / Android 17 / arm64，4 张图 × 6 轮 = 96 次识别调用，44 个人工标注行，NFKC 归一后逐行精确匹配。

**本机真机实测**：Redmi xaga / Android 14 / MIUI V816，对本项目真实截图运行 ML Kit 16.0.1（结果见 `docs/mlkit-real-device-output.md`）。

---

## 三、ML Kit 实测结论（本项目真实截图）

```
引擎: ML Kit text-recognition-chinese 16.0.1
耗时: 249ms
```

**优点**
- 速度极快（249ms），体积最小（APK 增量 19.4 MiB）
- 集成成本几乎为零，官方维护，API 稳定

**实测暴露的缺陷**
1. **选项标签误识**：单选圆圈被识成 `0`/`O` → `A.`→`0A.`、`B.`→`OB.`、`C.`→`OC.`
2. **题干尾部丢失**：`[ ]。( )` 被拆到另一行且识成 `1。()`
3. **element 粒度拆分**：标签与文字分离成两个块
4. **中文逐字空格**（部分场景）
5. **状态栏/图标伪文字**：`G〇O`、`Eo5 c c2` 等噪声行

**这些缺陷对本项目的影响与缓解**

| 缺陷 | 影响 | 缓解措施（已实现） |
|---|---|---|
| 标签误识 | **严重**：整行被丢弃 → 选项缺失 → 点错位置 | `OcrTextCleaner.fixMislabelledOptions`（0A.→A.）+ `OcrScreenParser.optionBadLabel` |
| 题干断行 | 中：题干不完整 → 相似度下降 | `StemPostProcessor.merge`（占位符续行合并） |
| element 拆分 | 中：标签与文字分离 | `pendingLabel` 合并机制 |
| 噪声行 | 轻 | `OcrTextCleaner` 噪声行过滤 |
| 中文空格 | 轻：归一化时会被吸收 | `TextNormalizer` 去空白 + `spaceBetweenCjk` 合并 |

**修复后实测**：`Click(indices=[1]) score=1.0` —— 精确命中「1-2秒」。

> 关键设计：**匹配引擎只认文字不认字母**（题库答案字母 → 题库选项文字 → 屏幕文字）。
> 这让「标签误识」从致命降级为可清洗的表面噪声，是本项目能容忍 ML Kit 的根本原因。

---

## 四、是否应该换成 PaddleOCR？

### 支持换的论据
- 第三方真机基准：**ML Kit 真实界面漏 35%（13/20）**，PP-OCRv6 tiny 全中（20/20）
- 本项目场景与该基准高度同构（中文手机界面、找按钮文字）
- PP-OCRv6 tiny 速度已接近 ML Kit（750ms vs 521ms）

### 反对换的论据
1. **第三方基准的"漏行"不等于本项目会漏**。该基准统计的是「整行完全匹配」，
   且样本是通用界面；本项目的匹配引擎有 0.85 相似度兜底 + 归一化，
   实测中 ML Kit 的输出已被完整还原。
2. **本项目真正的瓶颈不是 OCR 精度，而是节点路径**。若微信小程序暴露了 WebView 文本，
   根本不会走 OCR；OCR 只是兜底路径。
3. **体积代价 2.7 倍**：19.4 → 52.8 MiB，且引入 ONNX Runtime + OpenCV 两套原生库（41.9 MiB）。
4. **集成成本高**：需下载模型、引入 AAR、处理 ONNX/OpenCV 依赖、增加 NDK 兼容负担。
5. **PP-OCRv6 tiny 也会误识别状态栏图标为「志」**——不是零噪声。

### 决策

**双引擎架构，默认 ML Kit，可切 PP-OCR**：

```
OcrRecognizer (接口)
├── MlKitOcrEngine      ← 默认，已实现，已实测
└── PaddleOcrEngine     ← 可选，需按需下载模型启用
```

理由：
- ML Kit 已实测可用且体积/速度最优，保持默认；
- PP-OCRv6 tiny 作为**用户可选**的高精度模式（愿意多装 30MB、需要更高准确率时启用），
  解决"第三方基准显示 ML Kit 漏行"的场景；
- 引擎切换不影响下游（`OcrScreenParser` → `MatchDecider` 完全共用）。

---

## 五、适用场景建议

| 场景 | 推荐引擎 | 理由 |
|---|---|---|
| 日常练习、追求轻量 | ML Kit（默认） | 249ms、19MB、已实测可用 |
| 选项文字复杂/识别率不足 | PP-OCRv6 tiny | 真实界面标注行全中 |
| 纯英文/多语言界面 | ML Kit | 多语言支持更全（拉丁/日/韩） |
| 需要置信度/自定义模型 | PP-OCR（支持自定义模型路径） | ML Kit 闭源不可定制 |
| 绝不能接受联网 | 两者皆可 | 都支持端侧；**云端 OCR 直接排除** |

---

## 六、注意事项

### 通用
1. **坐标精度**：识别框要取**文字块中心**，不要取整行 bbox 的左上角，否则点到相邻选项。
2. **缩放**：ML Kit 对小字（<24px）识别率下降明显（基准 6/8），
   建议截屏后按需放大 1.5~2 倍再识别，代价是耗时。
3. **置信度阈值**：本项目用「文字完全匹配或相似度 ≥0.80」作为可点击条件，
   等价于一个隐式置信度门槛；不要为了提高命中率而放宽到「包含即点」。
4. **点击验证**：识别正确 ≠ 点击正确。点完应重新截屏校验题干/选项状态变化（已实现）。
5. **降级策略**：OCR 置信度不足时应暂停人工，而不是猜（已实现 `FlowDecision.Pause`）。

### ML Kit 特有
- 必须用 **bundled** 模型（`text-recognition-chinese`，非 `play-services` 依赖版），
  否则在没有 Google Play 服务的设备上完全不可用。
- `TextRecognizer` 是重量级对象，**只创建一次**，别在每帧创建（否则内存暴涨）。
- `takeScreenshot` 必须在主线程调用。

### PaddleOCR 特有
- 模型文件需自行下载放入 `assets`，注意 `.onnx` 的 16KB 对齐要求（Android 15+）。
- ONNX Runtime + OpenCV 共 41.9 MiB 原生库，需配置 `abiFilters` 只保留 arm64。
- 推理建议 4 线程；`detBoxThresh` 漏框时降到 0.5，`detLimitSideLen` 小字漏检时调大。

### 合规（本项目硬约束）
- **禁止云端 OCR**：需要 INTERNET 权限且截图离机，违反"数据全本地"的承诺。
- 引擎均端侧推理，不上传任何图像内容。

---

## 七、参考资料

- PaddleOCR Android 官方部署文档：<https://paddlepaddle.github.io/PaddleOCR/main/version3.x/inference_deployment/cross_platform/android_deployment.html>
- 真机基准（ML Kit vs PP-OCRv5/v6）：<https://github.com/linkecoding/wukong/blob/main/docs/ocr-v6-comparison.md>
- ML Kit 文本识别文档：<https://developers.google.com/ml-kit/vision/text-recognition/v2/android>
- 相似项目架构参考：AutoMaster（无障碍+MediaProjection+OCR+OpenCV）、Mika（控件树残缺时 OCR 兜底）
