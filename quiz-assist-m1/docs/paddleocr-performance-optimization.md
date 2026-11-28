# PaddleOCR 性能优化与提速方案调研（含本项目真机实测）

> 日期：2026-11-28
> 检索关键词：PaddleOCR speed optimization / PaddleOCR performance / PaddleOCR 加速 / PaddleOCR 提速 / PaddleOCR inference optimization / onnxruntime mobile performance
> 运行环境基线：Android arm64（Redmi 22041216C，Dimensity 810，Android 14）· PP-OCRv6 tiny ONNX · ONNX Runtime Android 1.24.3 · 纯 Kotlin 前后处理
> 结论先行：**本项目最大瓶颈不是模型推理，而是自研 DB 后处理的分配开销——已修复（585→342ms）**；
> 检索到的主流加速手段中，对「移动端 CPU + 已用 tiny 模型 + 已用 ORT」的我们大多不适用或已用满，详见分类清单与排除理由。

---

## 一、优化前后本项目耗时结构（真机 profile，q7 压力帧 28 框）

| 阶段 | 优化前(暖机) | 优化后(暖机) | 说明 |
|---|---|---|---|---|
| det-pre（缩放归一化） | 79ms | 28ms | **16ms** | 第三列=det-pre 定点化后（§三.2） |
| det-run（ORT 推理） | 111ms | 119ms | 114ms | 模型侧，见 §2.4 |
| **det-post（DB 后处理）** | **185ms** | **12ms** | 12ms | ★第一轮优化点 |
| rec-loop（27 框识别） | 151ms | 156ms | 149ms | 批处理实测 +23ms 已否决（§2.3） |
| nav-fb（ROI 兜底） | 7ms | 7ms | 9ms | 仅缺按钮时触发 |
| **整页稳定耗时** | **585ms** | **342ms** | **319ms** | 首轮（含加载）1444→885ms |

---

## 二、GitHub/官方 检索结果分类清单

### 2.1 推理后端与引擎选择

| 方案 | 来源与热度 | 实测/官方数据 | 对本项目适用性 |
|---|---|---|---|
| **ONNX Runtime 替代 Paddle 原生引擎** | [RapidAI/RapidOCR](https://github.com/RapidAI/RapidOCR)（约 2 万 star，持续更新）：官方自述「ORT 推理比 PaddlePaddle 引擎快 4~5 倍」；[对比博客](https://rapidai.github.io/RapidOCRDocs/main/blog/2026-02-06/rapidocr-vs-paddleocr/)：同机 CPU 实测 0.93s vs 1.76s | ✅ **已在用**（本项目即 ORT + 官方 ONNX 导出） | 已吃满红利，无需再动 |
| **XNNPACK EP**（ORT Android CPU 优化后端） | [ORT 官方文档](https://onnxruntime.ai/docs/performance/tune-performance/extensions.html)；社区博客声称浮点模型 2~3 倍加速 | ⚠️ **真机 A/B 实测无效**：det1280 基线 585ms vs xnn 开 545ms（噪声级）。原因：det 含 ConvTranspose/Erf/Resize 不被 XNNPACK 接管，分区拷贝抵消收益；且我们瓶颈本不在推理 | 排除（数据见 §4） |
| **NNAPI EP** | ORT 官方移动调优文档明确「效果模型相关，必须实测」 | ❌ 未采用：MIUI 设备 NNAPI 驱动质量不稳、图分区回退复杂，风险>收益 | 排除 |
| **TensorRT / OpenVINO / MKLDNN / enable_hpi** | [PaddleOCR 高性能推理文档](https://www.paddleocr.ai/main/en/version3.x/inference_deployment/local_inference/high_performance_inference.html)（官方一键加速） | ❌ 全部为 PC/服务器方案（CUDA/x86），Android 不适用 | 排除（符合"排除特定硬件方案"要求） |
| **Paddle Lite（官方端侧运行时）** | [官方 Android 部署文档](https://www.paddleocr.ai/main/en/version3.x/inference_deployment/cross_platform/android_deployment.html)、PaddleOCR `deploy/lite` | 官方 SDK 基准（GM1900/Android9）：整页 420ms，其中 det 推理 311ms | ⚠️ 理论更快但**改动量大**：需 Linux 交叉编译 .so + opt 工具转 .nb 模型（无 Windows 官方工具）、JNI 桥接。当前 342ms 已达标，不划算 | 备选，不推荐现在做 |
| **ORT 版本升级 1.32.0** | Maven Central | ❌ **实测倒退**：同输入 det 推理 630ms（1.24.3 约 250ms），arm64 .so 从 24.6MB 涨到 34.6MB | 排除，锁定 1.24.3（版本兼容性警示） |

### 2.2 模型层

| 方案 | 依据 | 适用性 |
|---|---|---|
| **PP-OCRv6 tiny（当前）** | [官方 v6 速度表](https://www.paddleocr.ai/main/en/version3.x/algorithm/PP-OCRv6/PP-OCRv6.en.md)：tiny 在全部平台最快（M4 ORT 0.35s vs v5_mobile 1.10s；Xeon OpenVINO 0.20s vs 0.78s） | ✅ 已是最优档；换 small/medium 只会更慢 |
| **INT8 量化** | ORT 动态量化文档；社区 QDQ 放置技巧（[kenosis-core](https://crates.io/crates/kenosis-core/0.3.0) 声称比默认量化器再快 51%） | ⚠️ 谨慎：ORT **Android** 对量化 Conv 的 kernel 覆盖不全，收益不确定；tiny 模型参数已极少（1.7MB/4.3MB），量化主要省体积；需桌面工具链转换 + 精度回归。列为中期实验项 |
| **FP16** | 官方 FAQ `precision="fp16"` | ❌ 面向 GPU；ARM CPU 无 fp16 存储收益 |

### 2.3 输入与批处理（配置类，改动量小）

| 方案 | 依据 | 实测/预期 | 注意事项 |
|---|---|---|---|
| **det limit_side_len 降档** | 官方文档（默认 960；v6 SDK 用 64） | 真机 A/B：1280→960 总耗时 585→580ms、→768 543ms——**收益远小于预期**（det-run 仅 ~120ms），且 960 以下按钮小字漏检需依赖 ROI 兜底 | 维持 1280（召回优先）；ROI 兜底已消化低分辨率漏检 |
| **rec 按宽度分桶批处理** | 官方 Android SDK 配置项 `recBatchSize`；instagit 7 技巧之 batch_size | ❌ **已实现并实测否决**（2026-11-28）：rec 模型 batch 维确认为动态（shape=[-1,3,48,-1]），按宽排序分块+桶宽补零批推理功能正确（157 测试全绿），但真机 rec-loop **156→179ms（+23ms）**——本机单次 run 固定开销仅 2~5ms，桶宽补零的算力浪费（弱 A55 核算力受限）大于调用开销节省。代码已回退，保留单框循环 | 若未来换到调用开销更大的运行时/更多小框场景可重估 |
| **线程数调整** | ORT 文档 | 真机 A/B：threads 4→6 无收益（557 vs 585ms，噪声级）。Dimensity 810 = 2×A75+6×A55，4 线程已饱和 | 维持 4 |

### 2.4 前后处理实现（本项目实测收益最大）

| 方案 | 依据 | 实测 | 落地状态 |
|---|---|---|---|
| **DB 后处理零分配重写** | 自研 profile 定位（连通域逐像素对象分配 + 每帧 3MB visited/stack） | det-post **185ms→12ms**；整页 585→342ms | ✅ 已落地：scratch 缓冲跨调用复用 + 「每列顶/底极值点」建凸包（数学等价于全点集凸包，免排序、纯 int 交错数组零分配） |
| **ORT 输入常驻 direct buffer** | 真机踩坑：Java 堆 FloatBuffer 拷贝路径 8MB 输入 15.8s | 消除 16s 级停顿 | ✅ 已落地（OnnxOrtRunner） |
| **det 输入尺寸分桶（alignSideLen）** | 动态 shape 模型每新尺寸重优化 | 同尺寸复用执行计划 | ✅ 已落地 |
| **CLAHE/对比度增强** | [yuppautomator 实践](http://raw.githubusercontent.com/Shivamchauhan29/yuppautomator/refs/heads/main/README.md)、PaddleOCR FAQ 图像增强建议 | 未实施（属召回优化，见方向文档） | 备选 |

### 2.5 部署框架适配

| 方案 | 依据 | 适用性 |
|---|---|---|
| **官方 PaddleOCR Android SDK（ppocr-sdk AAR）** | 官方 Android 部署文档：SDK+Demo 分离、`PaddleOCRConfig` 参数化、`run_benchmark.sh` 自动化基准 | ⚠️ 它依赖 ONNX Runtime 1.21.1 + **OpenCV**（+18MB）。我们自研管线已对齐其能力且更省体积；**可借鉴其基准脚本设计**（10 测 3 预热、分阶段 P90/Stdev 表） |
| **官方分阶段计时 API**（detectionTimeMs/recognitionTimeMs） | 同上 SDK 文档 | ✅ 已借鉴：`PpOcrCore.recognize(stageTiming=...)` 回调 + 探针 `--ez profile true` |

---

## 三、已实施优化（本轮，含代码落点）

1. **DB 后处理零分配重写**（[PpOcrCore.kt](../app/src/main/java/com/local/quizassist/ocr/ppocr/PpOcrCore.kt) `dbPostProcess`/`minAreaRectFromColumns`）
   - 连通域 BFS 只记「每列顶/底点」，凸包输入从 ~2000 点/框 降到 ~2×列数且天然有序
   - visited/stack/colTop/colBot/hull 全部 scratch 复用，零每帧分配
   - 正确性：157 个 JVM 测试全绿（含 DB 合成用例 + 全部真实推理场景回归）
2. **det-pre 定点化**（`detPreprocess`）：双线性权重 1/1024 定点、4 邻域像素每输出点只读一次共享 3 通道、归一化融合为 v*mul−sub 预计算常数——det-pre 28→16ms；scale=1 时权重退化为恒等，数值与原实现一致
3. **rec 分桶批处理**：实现→实测→否决→回退（数据见 §2.3；功能验证期间 157 测试全绿，确认正确性后按性能证据移除）
4. **分阶段耗时剖析通道**：`recognize(stageTiming)` + 探针 `profile` 开关（生产默认 null 零开销）

### 优化后最终基线（真机稳定轮）

| 帧 | 优化前 | 优化后 | 备注 |
|---|---|---|---|
| q7 压力帧（28 框+兜底） | 585ms | **319ms** | det-pre16+run114+post12+rec149 |
| shot.jpg 真实答题页 | 476ms | **246ms** | 优于 ML Kit 基线 249ms，且按钮/题干召回更高 |

## 四、真机 A/B 数据（q7 压力帧，稳定轮）

| 配置 | 耗时 | 结论 |
|---|---|---|
| det1280 / xnn off / t4（基线） | 585ms | — |
| xnn on | 545ms | 噪声级，不采纳 |
| det960 | 580ms | 收益<预期（瓶颈不在 det-run） |
| det768 | 543ms | 同上，且需兜底补召回 |
| threads 6 | 557ms | 无收益 |
| **det1280 + DB 后处理重写** | **342ms** | ★采纳 |
| det1280 + rec 分桶批处理 | 378ms（rec-loop +23） | ❌ 否决：补零算力浪费 > 调用开销节省，已回退 |
| det1280 + DB 重写 + det-pre 定点（最终） | **319ms** | ★采纳 |

## 五、下一步优先级（按改动量小→大）

1. ~~rec 按宽度分桶批处理~~ → **已实现并实测否决**（+23ms，见 §四；代码已回退）
2. ~~det-pre 盒式/定点化~~ → **已落地**（28→16ms，见 §三.2）
3. INT8 动态量化桌面实验（收益不确定，先桌面 ORT 验证再决定）
4. 官方 SDK 式自动化基准脚本（`run_benchmark.sh` 思路，回归防退化）
5. 剩余耗时结构（q7 帧 319ms）：det-run 114ms + rec-loop 149ms 已占 82%——进一步提速只能走
   模型/后端层（INT8、Paddle Lite 重估）或场景层（ROI 裁剪识别），纯代码层空间已基本榨干

## 六、排除清单（避免无效尝试）

- TensorRT/OpenVINO/MKLDNN/enable_hpi/FP16：PC/GPU 专属
- XNNPACK、threads>4、ORT 1.32.0、大幅降低 det 分辨率：**本项目真机 A/B 无收益或倒退**（数据见 §4）
- Paddle Lite 迁移、TFLite 转换：改动量大/非官方模型通道，当前时延已达标
- INT8：ORT Android 支持面存疑，仅列为实验项
