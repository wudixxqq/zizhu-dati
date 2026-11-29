# 安卓屏幕内容识别方案检索与选型（2026-11-29）

> 背景：排查 q19「屏幕未找到答案文字」后，评估「是否还有比现有方案更高效的安卓屏幕内容识别方式」。
> 现状基线：无障碍节点树优先 → 失败回退 `AccessibilityService.takeScreenshot` + PP-OCRv6 tiny（ONNX/ORT），
> 真机整页稳定 **319ms**（det-pre 16 + det-run 114 + det-post 12 + rec-loop 149），
> 已优于 ML Kit 基线 249ms（详见 [paddleocr-performance-optimization.md](paddleocr-performance-optimization.md)）。
>
> 结论先行：**不存在更快的通用 OCR 引擎可换**（PP-OCRv6 tiny 已是官方最快档）；
> 真正的效率增量不在「换引擎」，而在 **①减少要 OCR 的像素** 与 **②减少要 OCR 的次数**。
> 另有一条更本质的路线（端侧 GUI grounding 小模型 / 端侧 VLM）尚不成熟，列为观察项。

---

## 一、检索到的候选方案与判定

### 1.1 端侧 OCR 引擎（换引擎路线）

| 方案 | 检索依据 | 对本项目适用性 |
|---|---|---|
| **PP-OCRv6 tiny（当前）** | [官方 v6 文档](https://www.paddleocr.ai/main/en/version3.x/algorithm/PP-OCRv6/PP-OCRv6.html)：tiny 在所有平台最快（M4 ORT 0.35s vs v5_mobile 1.10s；Xeon OpenVINO 0.20s vs 0.78s）；[论文](https://www.alphaxiv.org/abs/2606.13108v1)：tiny 端到端 0.20s vs v5_mobile 0.78s | ✅ **已是最优档**，换 small/medium 只会更慢更大 |
| RapidOCR + ONNX Runtime | [官方对比博客](https://rapidai.github.io/RapidOCRDocs/main/blog/2026/02/06/rapidocr-vs-paddleocr/)：同机 CPU 0.93s vs PaddleOCR 1.76s | ⚠️ **已等价**：RapidOCR 的加速手段正是「ORT 推理 + 官方 ONNX 导出」，本项目早已是该配置，无额外收益 |
| ML Kit text-recognition-chinese | [官方文档](https://developers.google.cn/ml-kit/vision/text-recognition/v2/android) | ❌ 本项目已迁走：真实界面漏行率 35%（13/20），且存在简繁混淆（题→題）、标签误识（0A./OB.）等固有缺陷 |
| Paddle Lite 端侧运行时 | [官方 Android 部署文档](https://www.paddleocr.ai/main/en/version3.x/inference_deployment/cross_platform/android_deployment.html)：官方 SDK 基准整页 420ms（det 推理 311ms） | ⚠️ 理论可能更快，但需 Linux 交叉编译 .so + opt 转 .nb 模型（无 Windows 官方工具）+ JNI 桥接。**本项目 319ms 已达标，不划算** |
| TensorRT / OpenVINO / MKLDNN / FP16 | [官方高性能推理文档](https://www.paddleocr.ai/main/en/version3.x/inference_deployment/local_inference/high_performance_inference.html) | ❌ PC/GPU 专属，Android 不适用 |
| INT8 动态量化 | [ORT 量化文档](https://onnxruntime.ai/docs/tutorials/mobile/)：可省约 4× 体积 | ⚠️ tiny 模型已仅 1.7/4.3MB，体积已无压力；ORT Android 对量化 Conv kernel 覆盖不全，**收益不确定**，列为实验项 |
| 云端 OCR（百度/腾讯/PP-OCRv6 AI Studio） | [Screen Translator 评测](https://hysenlabs.com/projects/ciddwd-overlay-translator) 列了云端通道 | ❌ **违反本项目硬约束**（数据全本地、免 Root 离线），直接排除 |

### 1.2 采集层（换采集路线）

| 方案 | 说明 | 判定 |
|---|---|---|
| `AccessibilityService.takeScreenshot`（当前，Android 11+） | 无需授权弹窗 | ✅ 已是最低摩擦路径 |
| MediaProjection + ImageReader（Android ≤10 兜底） | 需用户授权一次 | 已是兜底 |
| [MediaProjection 尺寸变化回调](https://developer.android.com/media/grow/media-projection) `onCapturedContentResize()` | 旋转/分屏时对齐捕获内容 | ⚠️ 属稳定性改进，非效率 |
| **帧差 / 变化区域检测** | 只在画面变化时重新 OCR；`framesieve` 等方案用「降采样+灰度+亮度阈值 + 16×9 网格分块」把 1080p 帧缩到 ~240×135 再比较，噪声像素被滤掉 | ★ **推荐**：本项目每题必 OCR 一次，但「上一题」按钮点击后到新题渲染存在等待窗口，**跳过未变帧可直接省掉整轮 319ms** |

### 1.3 识别路线（换识别范式）

| 方案 | 检索依据 | 判定 |
|---|---|---|
| 端侧 GUI grounding 小模型（GoClick，230M 参数，专为端侧 GUI 元素定位设计） | [论文评测](https://www.themoonlight.io/fr/review/goclick-lightweight-element-grounding-model-for-autonomous-gui-interaction) | ⏳ 观察项：直接输出元素坐标，天然免 OCR。但需自训练/微调 + 引入模型体积，**且它只解决「定位」不解决「读题干」**——本项目仍需 OCR 读题干才能匹配题库 |
| 端侧 VLM（Qwen2.5-VL / GoClick / Set-of-Marks） | [ScreenSpot Mobile 榜单](https://www.sota2.com/research/sota/gui-grounding-on-screenspot-mobile-v1)、[FocusUI](https://arxiv.org/html/2601.03928)、[AdaGround](https://arxiv.org/html/2610.36874) | ❌ 不适合本项目：① 7B 级模型无法在普通手机端侧实时跑；② 我们的答案必须与**题库文字逐字对齐**才能匹配，VLM 输出存在改写/幻觉风险；③ 离线约束 |
| 端侧生成式 AI（Gemini Nano / AICore / ML Kit GenAI Prompt API，可传图+文） | [Gemini Nano 文档](https://developer.android.com/ai/gemini-nano)、[ML Kit GenAI 概览](https://developers.google.cn/ml-kit/genai)、[Prompt API](https://developers.google.cn/ml-kit/genai/prompt/android) | ⏳ 观察项：系统级端侧模型，隐私合规。但：① 设备与机型覆盖不稳定；② 输出不确定，同样有改写风险；③ 延迟不可控 |
| 无障碍节点树（当前首选路径） | [Android 无障碍服务](https://developer.android.com/guide/topics/ui/accessibility/service)；微信小程序 [ARIA 无障碍](https://developers.weixin.qq.com/miniprogram/dev/devtools/aria.html) 需小程序方主动适配 | ✅ 已是首选（零误差、免截屏），但**小程序不暴露 WebView 文本**是既成事实（实测节点数 0），非本项目可解 |
| 端侧屏幕理解（StreamEmbed 类增量视觉编码） | [论文](https://arxiv.org/html/2611.18516v1)：屏幕变化是增量的，多数像素跨帧重复 | ⏳ 概念借鉴：印证「增量/变化检测」是正确方向 |

---

## 二、可落地的效率增量（按性价比排序）

| 优先级 | 方案 | 预期收益 | 改动量 | 风险 |
|---|---|---|---|---|
| **P0** | **帧差跳过未变帧**：对上一帧做降采样灰度比较，画面无实质变化则复用上轮快照 | 未变帧 **省 319ms 全额**（约 10~30% 的轮次） | 小（新增 ~80 行 + 单测） | 低——只在「画面确实变了」时才 OCR |
| **P0** | **检测-识别解耦的两阶段 OCR**：先用 det 拿框，对**低置信/已匹配过**的框跳过 rec | rec-loop 149ms 占比 47%，稳定期可省一半 | 中（需给 rec 结果加置信度门限 + 缓存） | 中——门限过紧会漏读，务必配「未命中即回退全量 rec」 |
| P1 | **ROI 裁剪前置**：已实现「手动识别区域」+ 选项区放大二次识别，可进一步把 det 输入尺寸按区域自适应（当前 det 固定 1280） | det-pre+det-run 合计 130ms 可再降 | 中 | 中 |
| P1 | **rec 结果按内容缓存**：相同文字块的 rec 结果复用（题库固定 → 屏幕选项文字高度重复） | 稳定期 rec-loop 可近零 | 小 | 低——需按「裁剪图像素哈希」而非仅按文字做 key |
| P2 | INT8 量化实验（先桌面 ORT 验证精度，再上真机） | 体积 -75%，速度未知 | 中 | 中——需精度回归 |
| P2 | Paddle Lite 迁移 | 官方基准 420ms（对比我们 319ms，**官方数字反而更慢**） | 很大 | 高 |

---

## 三、明确的排除结论（避免后续重复尝试）

- **换 OCR 引擎**：PP-OCRv6 tiny 已是官方最快档，RapidOCR 的加速点（ORT+官方 ONNX）本项目已用满 → **无增益**
- **Paddle Lite / TFLite 转换 / NNAPI / XNNPACK / threads>4 / ORT 1.32.0 / 大幅降 det 分辨率**：已在 [paddleocr-performance-optimization.md](paddleocr-performance-optimization.md) 真机 A/B 实测**无收益或倒退**
- **端侧 VLM / GUI grounding 模型**：改写风险 + 体积 + 延迟三重不满足「答案文字必须与题库逐字对齐」这一硬需求
- **云端 OCR**：违反数据本地化硬约束

---

## 四、最终建议

1. **本次 q19 问题的修复不在识别层，而在匹配层**（见 [q19-answer-not-found-investigation.md](q19-answer-not-found-investigation.md)）——
   屏幕内容**识别完全正确**（题干 + 4 选项全中），错在「匹配到了错的题」。换任何识别方案都修不好它。
2. 后续提效走 **「减少像素 / 减少次数」** 两条路（P0 两项），而非「换引擎」。
3. 端侧 VLM（Gemini Nano / GoClick）保持观察，等其在小模型化 + 输出确定性上有实质进展再评估。

---

## 参考

- [PaddleOCR v6 简介与速度](https://www.paddleocr.ai/main/en/version3.x/algorithm/PP-OCRv6/PP-OCRv6.html)
- [PP-OCRv6 Android 部署（官方 ONNX+ORT）](https://www.paddleocr.ai/main/en/version3.x/inference_deployment/cross_platform/android_deployment.html)
- [RapidOCR vs PaddleOCR 速度对比](https://rapidai.github.io/RapidOCRDocs/main/blog/2026/02/06/rapidocr-vs-paddleocr/)
- [ML Kit 文本识别（Android）](https://developers.google.cn/ml-kit/vision/text-recognition/v2/android)
- [ORT 移动端部署与量化](https://onnxruntime.ai/docs/tutorials/mobile/)
- [Gemini Nano / AICore](https://developer.android.com/ai/gemini-nano)、[ML Kit GenAI](https://developers.google.cn/ml-kit/genai)
- [GoClick：端侧轻量 GUI grounding](https://www.themoonlight.io/fr/review/goclick-lightweight-element-grounding-model-for-autonomous-gui-interaction)
- [StreamEmbed：屏幕增量视觉编码](https://arxiv.org/html/2611.18516v1)
