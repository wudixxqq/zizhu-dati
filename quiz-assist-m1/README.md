# QuizAssist M1 — 题库导入 + 匹配引擎

对应《Android自动答题辅助程序设计.md》的 M1 阶段交付。
纯 JVM 可测的核心引擎 + Android（Room）落库层，不含 UI 与无障碍服务（M2/M3 交付）。

## 模块结构

```
app/src/main/java/com/local/quizassist/
├── core/                          # 纯 Kotlin，零 Android 依赖，全部可 JVM 单测
│   ├── TextNormalizer.kt          # 归一化：去题号/全角转半角/去标点空白/小写
│   ├── Similarity.kt              # LCS 相似度
│   ├── model/Models.kt            # QuestionType / BankOption / Question / MatchResult
│   ├── matcher/QuestionMatcher.kt # 题干匹配：精确索引 + LCS 兜底（阈值 0.85）
│   └── answer/
│       ├── AnswerResolver.kt      # 题库答案字母/对错 → 本题选项文字（乱序兼容第一步）
│       └── ScreenOptionMatcher.kt # 文字答案 → 屏幕选项下标（乱序兼容最终步）
├── data/
│   ├── xlsx/MiniXlsxReader.kt     # 轻量 xlsx 读取（Zip+XmlPullParser，无 POI 依赖）
│   ├── import/
│   │   ├── QuestionBankParser.kt  # 行数据 → Question（表头动态定位列，含 Skip 记录）
│   │   └── QuestionBankImporter.kt# 解析 → 跨 sheet 去重 → 全量落库
│   └── db/                        # Room：QuestionEntity / QuestionDao / Database
└── app/src/test/java/com/local/quizassist/   # 4 个测试类，25+ 断言
    ├── CoreTextTest.kt            # 归一化 & 相似度（含截图题干 vs 题库题干一致性）
    ├── MatcherTest.kt             # 匹配引擎（真实题库样例：乱序/同义/缺失/冲突）
    ├── ParserTest.kt              # 题库解析（单选/多选/判断/坏答案跳过/列序自适应）
    └── XlsxAndImportTest.kt       # xlsx 读取（内存构造合法 xlsx）+ 导入去重落库
tools/VerifyBank.kt                 # 真实题库校验 CLI（解析/去重/自匹配/答案映射复核）
```

## 构建与测试

```bash
# JVM 单测（无需真机）
./gradlew :app:testDebugUnitTest

# 完整构建需 Android SDK（本仓库未提交 local.properties）
./gradlew :app:assembleDebug
```

## 题库格式（两种都支持，按文件内容自动识别）

### 1) 明文 txt（推荐，可读可手改）
答案直接写在题干后的括号里，选项逐行写：

```
1.世界最高的山峰是(A)
A.珠穆朗玛峰
B.勃朗峰
C.汉科乌马山峰
D.腾格里峰

2.心肺复苏时胸外按压的深度为(B)
A.4-5cm
B.至少5cm
C.5-6cm

3.骨折伤员固定伤处力求稳妥牢固，要固定骨折的两端和上下两个关节。(对)
A.对
B.错
```

规则：
- 题干行可带序号（`1.` / `1、` / `1．`），行尾括号是答案：字母(A/AB…) → 单选/多选，`对/错` → 判断题；
- 选项行 `字母 + 分隔符(. 、 ． : :)` + 文字；判断题也写 `A.对 / B.错`；
- 空行分隔题目，一个题干占一行；
- 缺答案标记、答案字母找不到对应选项的行会被跳过并在导入报告里给出原因。

现成文件：`题库_简明版.txt`（由原 xlsx 导出，177 题，导出→重新解析可无损还原，见 `BankTextFormatTest`）。

### 2) 原 xlsx（多 sheet：判断题/单选题/多选题/填空题）
列布局：题干 | 选项（`A、xxx#B、xxx`）| 答案 | 难度 | 题型 | 解析。

导入：主界面「选择题库文件（XLSX）」按钮 → 自动按内容嗅探 xlsx/txt → 全量替换落库。

依赖：AGP 8.5.2 / Kotlin 1.9.24 / Room 2.6.1 (KSP)。
`testImplementation("net.sf.kxml:kxml2:2.3.0")` 仅为 JVM 测试环境提供 XmlPullParser 实现；Android 运行时内置，不会打包。

## 验证结果（已完成）

1. **JUnit 单测**：4 个测试类共 **19 个用例全部通过**（归一化/相似度/匹配器/选项乱序/判断题同义/解析/内存构造 xlsx 读取/导入去重落库）。
2. **真实题库全链路**（`tools/VerifyBank.kt`，可直接用原始 xlsx 运行）：

```
sheet=判断题  rows=77 parsed=76 kept=65 skipped=0   ← 11 题重复
sheet=单选题  rows=65 parsed=64 kept=61 skipped=0   ← 3 题重复
sheet=多选题  rows=56 parsed=55 kept=51 skipped=0   ← 4 题重复
sheet=填空题  rows=1  parsed=0  kept=0  skipped=0   ← 空表
imported=177 duplicates=18 emptyAnswerTexts=0
selfMatch: exact=177 fuzzy=0 miss=0 badMultipleAnswerCount=0
```

与前期人工分析（195 题、约 18 题重复、去重后 177 题）完全吻合；
177 题题干全部精确自命中，多选题答案文字映射全部正确。

`tools/VerifyBank.kt` 用法：
```bash
java -cp <classes;kotlin-stdlib;kxml2;xmlpull> com.local.quizassist.VerifyBankKt <题库.xlsx>
```

## 关键设计决策

1. **不引 Apache POI**：POI-OOXML 在 Android 上体积 6MB+ 且需要大量 API desugaring。
   `MiniXlsxReader` 用 `ZipFile + XmlPullParser` 直接读 OOXML（共享字符串 + 内联字符串 + 数字单元格 + 按列字母定位），覆盖题库导出格式。
2. **乱序兼容链路**：`题库答案字母 → AnswerResolver → 本题选项文字 → ScreenOptionMatcher → 屏幕选项下标`。
   全程只认文字；字母仅作为题库内部索引，永不参与屏幕匹配。
3. **列动态定位**：按表头文字找「题干/选项/答案」列，平台导出列序变化不影响解析。
4. **去重**：题干归一化后为键，跨 sheet 全局去重（实测题库约 18 题重复）。
5. **保守失败**：匹配不到返回 null/空，不猜测；`Skip` 记录原因，供"未收录题"日志（M4 接 UI）。
6. **持久化零第三方依赖**：不用 JSON 库，选项/答案文字以 行/制表符 编解码（`OptionCodec`），数据源为 xlsx 单元格文本，编码前做防御性替换。

## 下一步接入点（M2/M3）

- M2 无障碍服务：`QuestionDao.getAll() → QuestionMatcher`，节点文本命中 `answerTexts` 直接 `ACTION_CLICK`。
- M3 OCR：ML Kit 行解析剥离 `"A. "` 前缀与坐标后，调 `ScreenOptionMatcher.match(type, answerTexts, screenOptions)`，
  用返回的 `optionIndices` 对应到 OCR bounding box 做手势点击。
- 判断题屏幕端同义词（对/正确/√、错/错误/×）已内置于 `ScreenOptionMatcher`。

## 合规边界（延续设计文档）

仅限练习模式；上层流程（M2 状态机）必须实现"禁止点击提交试卷"约束；无 INTERNET 权限，题库数据全部本地。

---

# M2 — 无障碍服务 + 节点文本点选翻页（本次交付）

在 M1 之上跑通「节点文本路径」的连续练习闭环：**识别 → 匹配 → 点选 → 翻页 → 循环**。
节点能读到文本就免 OCR、零误差；OCR 兜底（M3）以扩展点预留。

## M2 新增模块

```
app/src/main/java/com/local/quizassist/
├── a11y/
│   ├── NodeSnapshot.kt            # AccessibilityNodeInfo 的纯数据快照（跨线程安全）
│   └── QuizAccessibilityService.kt# 无障碍服务：节点遍历/文本采集/点击(ACTION_CLICK+手势)/合规拦截
├── engine/
│   ├── model/FlowModels.kt        # ScreenOption/ScreenSnapshot/FlowDecision/FlowState/QuizStats
│   ├── NodeScreenParser.kt        # 纯 Kotlin：节点文本行 → 题目快照(题干/选项/题型/翻页按钮/提交页)
│   ├── MatchDecider.kt            # 纯 Kotlin：串联 M1 两级匹配 → 点击决策(乱序兼容)
│   ├── FlowPolicy.kt              # 纯 Kotlin：翻页判定/重试次数/连续失败阈值/失败计数器
│   └── QuizFlowController.kt      # 主循环状态机，后台协程驱动，主线程执行无障碍动作
res/xml/accessibility_service_config.xml    # canPerformGestures + canRetrieveWindowContent
res/values/strings.xml / themes.xml
app/src/test/java/.../M2EngineTest.kt        # 7 个 JVM 单测
```

## 关键设计

1. **节点优先**：`collectTextLines()` 取 WebView 暴露的题目文本，`NodeScreenParser` 解析出题干/选项/题型，绝大多数小程序无需 OCR。
2. **乱序兼容贯穿**：`ScreenOption` 已剥离字母前缀；`MatchDecider` 用 `QuestionMatcher` 命中题干 → 取题库文字答案 → `ScreenOptionMatcher` 按文字命中屏幕选项下标，屏幕 ABCD 顺序无关。
3. **点击双通道**：可点击节点走 `ACTION_CLICK`（最可靠）；仅可定位节点走 `dispatchGesture` 坐标点击；叶子节点优先。
4. **翻页判定**：点「下一题」后重新采集，题干归一化后变化才算翻页成功；失败重试 3 次（间隔 800ms）。
5. **保守兜底**：未收录题记日志并跳过（保持练习连续）；歧义/缺失暂停人工介入；连续 5 题失败判定页面改版自动暂停。
6. **线程模型**：主循环 `Dispatchers.Default`，所有无障碍调用切 `Dispatchers.Main`，避免跨线程持有节点。

## 合规硬约束（代码层）

- `QuizAccessibilityService.clickSubmitGuard = true`（默认）：任何「提交试卷/交卷/确认提交」按钮点击一律拒绝。
- 主循环检测到提交页 `isSubmitScreen` 立即 STOP，永不自动交卷。
- 暂停/停止每步检查，一键即时生效；无 INTERNET 权限，数据全本地。

## 验证结果（本机 JVM 直编直测）

```
主代码 40 class 编译通过（core + data + engine 纯逻辑层）
JUnit 26/26 通过：M1 原 19 个 + M2 新增 7 个（单选/多选乱序、判断同义、未收录、提交拦截、翻页判定、失败计数）
```
说明：本机无 Android SDK，`a11y/` 与 `QuizFlowController`（含 Android/Room 依赖）未在 JVM 侧编译，需 IDE/CI 的 `assembleDebug` 确认；纯逻辑层已全部实测通过。

## 下一步（M3/M4）

- M3：ML Kit OCR 兜底路径，行解析产出 `ScreenSnapshot` 注入 `captureFallback`，用 `ScreenOptionMatcher` + bounding box 手势点击。
- M4：悬浮窗控制面板（开始/暂停/停止/状态）、未收录题截图日志、练习统计 UI。

---

# M3 / M4 — OCR 兜底 + 控制面板（本次交付）

在 M2 之上补齐 **OCR 兜底路径**（节点读不到文本时启用）与 **完整 UI 层**（主界面 / 悬浮窗控制面板 / 未收录题管理），
并用**真实题库 + 真实页面截图**完成端到端验证。

## M3：OCR 兜底路径

```
app/src/main/java/com/local/quizassist/
├── engine/
│   ├── OcrScreenParser.kt   # OCR 文本块(带坐标) → ScreenSnapshot（纯 Kotlin，可 JVM 单测）
│   └── CaptureCoordinator.kt# 组合采集：节点路径优先 → 失败回退 OCR
└── ocr/
    ├── OcrRecognizer.kt     # OCR 门面（保留无参契约；现由 PaddleOCR 驱动）
    ├── PaddleOcrEngine.kt   # PaddleOCR PP-OCRv6 tiny（Mobile/Slim，官方 ONNX + ONNX Runtime，端侧离线）
    └── ScreenCapture.kt     # 截屏：Android 11+ 无障碍 takeScreenshot / 低版本 MediaProjection
```

> **2026-11-27 引擎迁移**：OCR 兜底路径已从 ML Kit 完整替换为 PaddleOCR PP-OCRv6 tiny（Mobile/Slim 轻量线，
> 官方 ONNX 导出 + `onnxruntime-android`），上层业务零修改。真机稳定时延 343~533ms，全场景测试见
> [docs/ocr-paddle-migration-report.md](docs/ocr-paddle-migration-report.md)。

- **同构设计**：OCR 产出的 `ScreenSnapshot` 与节点路径完全同构，下游匹配、决策、点击逻辑 100% 复用。
- **坐标点击**：`ScreenOption.center` 携带像素坐标，节点匹配失败时用 `dispatchGesture` 手势点击。
- **懒加载**：只有节点路径解析不出题目才截屏 + OCR，避免无谓耗电。

## M4：控制面板与 UI

```
ui/
├── MainActivity.kt       # 主界面：无障碍引导 + 题库导入(SAF) + 开始练习 + 未收录题入口
├── PracticeService.kt    # 前台服务：保持进程存活，承载控制面板
├── PracticeSession.kt    # 会话控制器：无障碍服务 ↔ 主循环 ↔ 悬浮窗 ↔ 前台通知
├── FloatingPanel.kt      # 悬浮窗：开始/暂停/停止/区域/关闭 + 实时状态与统计，可拖动 + 右下角抓手可缩放
├── UnmatchedActivity.kt  # 未收录题管理：查看 / 导出 / 清空
└── UnmatchedLog.kt       # 未收录题本地日志（应用私有目录，无存储权限）
engine/
├── PanelResize.kt        # 悬浮窗尺寸钳制（最小/最大尺寸、屏幕内回移、内容高度底线）纯逻辑
└── PanelLayout.kt        # 悬浮窗内部布局算术（列宽/统计行数/自然尺寸）纯逻辑
res/layout/activity_main.xml / activity_unmatched.xml / view_floating_panel.xml
res/drawable/ic_resize_handle.xml  # 右下角缩放抓手（三道对角线）
```

**悬浮窗可缩放**（2026-11-29）

- 右下角标准对角线抓手，拖拽**同时**调整宽高，实时生效；窗口尺寸由 `wrap_content` 改为显式像素宽高。
- 内部自适应：左列 `width=0dp + weight=1` 跟随窗口宽度换行（`maxWidth` 跟随列宽）；
  统计区 `maxLines` 按可用高度自适应（窗口变高展示更多统计行）；提示区 `ScrollView` 兜底，答案永不截断。
- 尺寸下限分两档，保证「按钮 + 状态行 + 统计行」始终完整可见（`PanelResize` / `PanelLayout` 纯逻辑 + JVM 单测）：
  竖排档 156×190dp（文本列保底 48dp + 按钮 1×4）；高度要低于 190dp 且宽度达标时按钮自动改排 2×2 网格，可继续缩到 234×118dp。
  任何拖拽路径触到另一档门槛时该维度「停住」而非跳变，四个按钮全程可点。
- 用户拖过抓手后尺寸完全由用户接管，不再随内容自动变化；抓手与文本列/按钮列横向永不相交，
  底部不再预留整宽 32dp 条带（回收给统计/提示区），纵向净空由高度下限保证。

## 真实数据验证（本机 SDK 构建 + 实跑）

构建环境：`C:/Users/Administrator/AppData/Local/Android/Sdk`（platforms 33-37，licenses 已接受），Gradle 8.9 wrapper，AGP 8.5.2 / Kotlin 1.9.24。

```
./gradlew :app:assembleDebug                 # BUILD SUCCESSFUL（APK 产出）
./gradlew :app:testDebugUnitTest             # BUILD SUCCESSFUL
./gradlew :app:testDebugUnitTest -PquizBank=<xlsx>
```

**全链路实战结果（真实题库 177 题 × 选项随机乱序）：**

| 路径 | 正确 | 失败 | 正确率 |
|---|---|---|---|
| 节点路径（无障碍文本） | 177 | 0 | **100%** |
| OCR 路径（元素级模拟） | 177 | 0 | **100%** |

**单元测试：41 个全部通过**（M1 19 + M2 7 + 真实页面 8 + OCR 5 + 真实题库全链路 2）。

## 本轮修复的真实缺陷（均由真实数据/截图暴露）

1. **「提交试卷」按钮常驻被误判为提交页** → 原本每题都会立即停止自动流程。
   修复：区分「常驻动作按钮」与「确认态文案」（确认提交/确定交卷…），只有后者才触发停止。
2. **统计卡/计时器污染题干** → 改为分区打分（题号前缀优先 + 长度兜底）。
3. **WebView 拆分「A.」与选项文字为两个节点** → 新增 pendingLabel 合并机制。
4. **纯数字选项被当作统计数值丢弃** → 题库实测存在 `8`/`10`/`16`/`40` 等纯数字选项；
   统计数值规则收紧为「≥2 位数字或含冒号」，且带字母上下文时不再排除。
5. **Room `Converters` 缺 `QuestionType` import** → KSP 阶段报错，JVM 编译无法暴露；Android 构建修复。
6. **`HardwareBuffer` 无公开 lock 方法** → 改用 `Bitmap.wrapHardwareBuffer(hw, colorSpace)`。
7. **`PracticeSession` 误 import `com.local.quizassist.MainActivity`**（实际在 `ui` 包）+ `Context.startForeground` 不存在 → 强转 Service。

## 合规边界（延续）

- 无 INTERNET 权限；题库、日志、截图全部本地。
- `clickSubmitGuard` 默认开启，提交类按钮一律拒绝点击；检测到提交确认页立即停止。
- 悬浮窗「暂停/停止」一键即时生效；匹配歧义一律暂停等待人工。
- 主界面常驻合规声明；未收录题仅本地记录，可由用户主动导出。

### 🔒 硬性边界：不依赖 ROOT（不可放宽）

本程序面向**普通用户、免 Root** 环境，全部能力仅依赖公开 API：

| 能力 | 使用的公开机制 | 是否需要 Root |
|---|---|---|
| 读取屏幕文本 | `AccessibilityService` 节点树 | 否 |
| 模拟点击 | `ACTION_CLICK` / `dispatchGesture` | 否 |
| 截屏（OCR 用） | `AccessibilityService.takeScreenshot`（Android 11+）/ `MediaProjection` | 否 |
| 题库导入 | Storage Access Framework（SAF）文件选择器 | 否 |
| 日志/截图落盘 | 应用私有目录 `filesDir` | 否 |
| 悬浮窗 | `SYSTEM_ALERT_WINDOW`（用户手动授权） | 否 |

**代码层约束（新增代码必须遵守）**
- 禁止引入任何 root 检测/提权库（su / Magisk / SuperSU / RootBeer 等）。
- 禁止使用 `Runtime.exec` / `ProcessBuilder` 调起 shell。
- 禁止直接访问外部存储路径（必须走 SAF 或应用私有目录）。
- 禁止声明 `MANAGE_EXTERNAL_STORAGE` 等高危存储权限。

> 说明：开发期用 `adb shell` + root 做日志抓取、节点 dump 等属于**调试手段**，
> 不进入 APK，也不构成运行期依赖；正式包在非 root 设备上必须功能完整。
