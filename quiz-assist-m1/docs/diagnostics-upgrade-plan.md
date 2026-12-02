# 诊断报告升级落地计划

> 目标：诊断报告从「环境类可定因」升级为「识别链路类也可定因」，实现全错误覆盖 + 精准根因定位。
> 依据：2026-12-02 全面评估（本会话 q22/q63/q93/Android17 四案例的实战证据链缺口）。
> 原则：每阶段独立可提交、可回归；Diagnostics 保持纯文本导出，图片附件只进分享链路。

---

## P1 修复既有缺陷 + 新增「9. 应用运行时状态」节

### 1.1 修复 versionCode 打印错误
- 文件：`app/src/main/java/com/local/quizassist/ui/Diagnostics.kt`（第 2 节，约 L50）
- 现状：`sb.appendLine("versionCode: ${...versionName}")` —— 标签是 versionCode，值是 versionName
- 改为：
  ```kotlin
  val pi = pm.getPackageInfo(context.packageName, 0)
  sb.appendLine("versionName: ${pi.versionName}")
  sb.appendLine("versionCode: ${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)}")
  ```

### 1.2 前台服务检测摆脱过时 API getRunningServices
- 文件：`app/src/main/java/com/local/quizassist/ui/PracticeService.kt`
  - companion object 增加：
    ```kotlin
    @Volatile private var instance: PracticeService? = null
    fun isAlive(): Boolean = instance != null
    ```
  - `onCreate` 末尾 `instance = this`；`onDestroy` 中 `instance = null`
- 文件：`Diagnostics.kt` 第 5 节：`isForegroundServiceRunning(context)` 整体替换为
  `PracticeService.isAlive()`（删除旧私有方法，不再反射字符串类名）

### 1.3 新增「9. 应用运行时状态」节（Diagnostics.export 末尾追加）
输出项与取值来源：

| 输出 | 取值 |
|---|---|
| 构建类型 | `(context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0` → debug/release |
| 屏幕 | `context.resources.displayMetrics`：宽×高 px、density、densityDpi |
| 区域模式 | `RecognitionRegion.mode`；激活时附 `RecognitionRegion.rect` |
| 面板遮罩 | `PanelMask.activeBounds`；`PanelMask.topBandPolicy` 实现类名 + `TOP_BAND_BOTTOM_INCLUSIVE` |
| 调试入口开关 | `context.resources.getBoolean(R.bool.show_debug_tools)` |
| 前台包名 | `QuizAccessibilityService.instance?.foregroundPackage()`（null 时输出「服务未连接」） |
| 微信版本 | `pm.getPackageInfo("com.tencent.mm", 0).versionName`（未安装输出「未安装」） |

**验收**：单测构造 Robolectric context 断言第 9 节包含上述键名；真机分享一次报告肉眼核对。

---

## P2 防御与救援触发统计（「10. 防御与救援统计」节）

### 2.1 新建计数器单例
- 新文件：`app/src/main/java/com/local/quizassist/engine/DefenseCounters.kt`
  ```kotlin
  object DefenseCounters {
      // 全部 AtomicInteger，进程启动起累计，报告导出时快照
      val ocrFallback = AtomicInteger()        // OCR 兜底成功
      val roiRestored = AtomicInteger()        // ROI 放大档补齐/恢复选项
      val rowBandRestored = AtomicInteger()    // 投影行带兜底恢复
      val navBandRestored = AtomicInteger()    // 底带补识别恢复翻页坐标
      val mergedBoxPause = AtomicInteger()     // 并框防御触发
      val stolenPause = AtomicInteger()        // 包含窃取防御触发
      val conflictPause = AtomicInteger()      // 冲突暂停（重采后仍冲突）
      val missRetryChar = AtomicInteger()      // 自愈重采·缺字类启动
      val missRetryConflict = AtomicInteger()  // 自愈重采·冲突类启动
      val missResolved = AtomicInteger()       // 自愈重采成功解开
      val disambigConsensus = AtomicInteger()  // 消歧：答案共识
      val disambigHits = AtomicInteger()       // 消歧：命中数
      val disambigScore = AtomicInteger()      // 消歧：得分差
      fun snapshot(): Map<String, Int>
      fun reset()                              // 仅供单测
  }
  ```

### 2.2 埋点位置（每处一行 `DefenseCounters.xxx.incrementAndGet()`）
- `CaptureCoordinator.kt`：
  - 「OCR 兜底成功」处（`ocrFallbackCount++` 旁）→ ocrFallback
  - 「选项区放大二次识别补齐/恢复」两处 → roiRestored
  - 「投影行带兜底恢复」→ rowBandRestored
  - 「区域底带放大补识别恢复翻页坐标」→ navBandRestored
- `MatchDecider.kt`：
  - 「答案共识消歧」→ disambigConsensus；「歧义消解」→ disambigHits；「得分消歧」→ disambigScore
  - 并框防御 `return Pause` 前 → mergedBoxPause
  - 包含窃取防御 `return Pause` 前 → stolenPause
  - `!screenMatch.isComplete` 且 conflict → conflictPause（最终暂停口径）
- `QuizFlowController.kt` 自愈循环：
  - `missRetry == 1` 启动日志处，按 `FlowPolicy.transientPauseKind(reason)` 分计 missRetryChar / missRetryConflict
  - `!stillTransient` 成功处 → missResolved

### 2.3 报告输出
- `Diagnostics.kt` 新增第 10 节：逐行 `键 = 计数`，并标注「进程启动以来累计」。

**验收**：MergedBoxDefenseTest 各场景补 delta 断言（注意全局计数：测试内先 `reset()` 再断言绝对值）；真机跑 10 题后报告计数与 RunLog 行数吻合。

---

## P3 当前题目快照 + 最近一帧 OCR 原始框清单

### 3.1 新建快照持有器
- 新文件：`app/src/main/java/com/local/quizassist/engine/DiagnosticsSnapshot.kt`
  ```kotlin
  object DiagnosticsSnapshot {
      @Volatile var updatedAt = ""       // 时间戳
      @Volatile var source = ""          // "节点" / "OCR" / "OCR+ROI补齐" / "OCR+投影"
      @Volatile var stem = ""
      @Volatile var type = ""
      @Volatile var optionsSummary = ""  // "A「xxx」@(x,y) | B…"（截断 200 字）
      @Volatile var nextButton = ""
      fun update(snap: ScreenSnapshot, source: String)
      fun reset()
  }
  ```
- 埋点：`QuizFlowController.runLoop` 每次 `captured != null` 后调用
  `DiagnosticsSnapshot.update(snapshot, 本轮采集来源)`（来源由 CaptureCoordinator 返回值附带或按
  `ocrFallbackCount` 是否增长判断——实现取简：CaptureCoordinator 增加 `lastSource: String` 只读字段）

### 3.2 OCR 原始框清单落盘
- 文件：`PaddleOcrEngine.kt` `recognizePixels`（boxes 产出后、清洗前）：
  ```kotlin
  runCatching {
      java.io.File(context.filesDir, "last_ocr_boxes.txt")
          .writeText(boxes.joinToString("\n") {
              "「${it.text}」 conf=${"%.3f".format(it.score)} 中心=(${it.centerX},${it.centerY})"
          })
  }
  ```
  每帧覆盖写，~2KB，失败静默（零影响主链路）。

### 3.3 报告输出
- `Diagnostics.kt` 新增：
  - 「11. 当前题目快照」：DiagnosticsSnapshot 全字段
  - 「12. 最近一帧 OCR 原始框（last_ocr_boxes.txt）」：全文（天然 ≤40 行）

**验收**：单测 DiagnosticsSnapshot.update/reset；Robolectric 跑 Diagnostics.export 断言 11/12 节键存在；真机对照 q93 型漏行——报告文本层即可看出「框清单只有 B~E 行」。

---

## P4 分享附带 OCR 原图（可选增强，独立提交）

### 4.1 图片压缩生成
- 文件：`MainActivity.kt` `shareDiagnostics()`：
  - `Diagnostics.export` 成功后，读 `files/debug_capture.png` → 长边缩到 ≤1080、JPEG 质量 60 → 写 `files/diagnose_share.jpg`
  - 生成失败（无图/IO 异常）→ 自动退回单 txt 流（现状），不影响分享

### 4.2 多流分享 Intent
- 同函数：
  ```kotlin
  val uris = listOfNotNull(txtUri, jpgUri?.let { FileProvider.getUriForFile(...) })
  send.type = if (uris.size > 1) "*/*" else "text/plain"
  send.clipData = ClipData.newUri(contentResolver, "诊断报告", uris[0]).apply {
      uris.drop(1).forEach { addClipDataRecord(it) }
  }
  send.putExtra(Intent.EXTRA_STREAM, uris[0])   // 兼容只读首流的接收端
  ```
- `file_paths.xml` 无需改（files-path "." 已覆盖）

**验收**：真机分享到微信文件传输助手，确认两个附件均送达、txt 可直接打开、jpg 可读；微信以外接收端（邮件）验证多流兼容。

---

## P5 回归与发布

1. 全量单测 + Robolectric + debug/release 双构建（每阶段各跑一次）
2. 真机全流程：练习 10+ 题 → 触发一次冲突/并框（或正常跑完）→ 点「分享诊断报告」→ 接收端核对 1~12 节 + 附件
3. 对照实验：Android 17 问题机重跑 q93 场景，验证「仅凭新报告文本即可定位漏行根因」
4. 提交粒度：P1、P2、P3、P4 各一个 commit；P4 可独立回滚

## 风险与约束
- DefenseCounters/DiagnosticsSnapshot 是进程级全局态：单测必须 reset，避免用例间污染
- `foregroundPackage()` 依赖无障碍服务实例，报告需在服务未连接时降级输出
- 多流分享在个别 ROM/接收端只取首流——txt 恒为首流保证核心报告必达
- P2/P3 埋点全部位于既有日志行旁（同一触发点），不新增任何判定分支，行为零漂移
