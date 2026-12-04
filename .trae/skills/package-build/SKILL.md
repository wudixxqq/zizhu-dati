---
name: package-build
description: 打包 quiz-assist-m1 Android 应用并自动递增版本号（每次打包 versionName +0.1，versionCode 同步推导）。Use when the user asks to 打包, build the APK, or release a new version. Do not use for plain compilation or unit tests only.
---

# 打包构建（版本号自动递增）

每次执行打包都必须先递增版本号，再构建、验证、提交。全量与增量打包走同一流程（Gradle 自动处理增量，版本号递增逻辑与构建缓存无关）。

## 1. 读取并递增版本号

版本定义在 `quiz-assist-m1/app/build.gradle.kts` 的 `defaultConfig` 块：

```kotlin
versionCode = <整数>
versionName = "X.Y"
```

递增规则（保证严格单调、无重复/错乱）：

- `versionName`：minor 部分 +0.1。如 `3.0 → 3.1`；`3.9 → 3.10`（字符串按整数递增，不进位到 major；如需 major 递增由用户明确指定）
- `versionCode`：由 versionName 推导 `major * 100 + minor`（如 3.1 → 301，3.10 → 310）。若现值 ≥ 推导值，则取现值 +1 并在报告中提示版本号历史不一致
- 用 Edit 工具修改 build.gradle.kts 中这两行，改完 Read 回读确认

## 2. 构建双版本

```powershell
cd quiz-assist-m1
$env:ANDROID_HOME="E:\Android\Sdk"
.\gradlew.bat :app:assembleDebug :app:assembleRelease --console=plain *> "$env:TEMP\package.log"
Select-String -Path "$env:TEMP\package.log" -Pattern "BUILD|FAILED|error:"
```

- 必须看到 `BUILD SUCCESSFUL`；PowerShell 的 NativeCommandError/exit -1 常为 stderr 噪声，以日志文件内容为准
- 产物：`app/build/outputs/apk/debug/app-debug.apk`、`app/build/outputs/apk/release/app-release.apk`
- 构建失败：修复后重跑，**不要**回滚版本号（版本已占用即视为已发布序号）

## 3. 提交版本变更

构建成功后单独提交版本号变更：

```powershell
git add quiz-assist-m1/app/build.gradle.kts
git commit -m "chore(release): vX.Y（versionCode N）——打包"
```

如用户要求推送，再 `git push`。

## 4. 报告

向用户报告：新版本号（versionName + versionCode）、两个 APK 的绝对路径与大小、构建耗时。用 `file:///` 链接 APK。

## 注意事项

- 同一次对话里连续打包：每次都重新读 build.gradle.kts 现值再 +0.1，不要凭记忆推算
- 装机验证（可选）：`adb install -r app/build/outputs/apk/debug/app-debug.apk`；MIUI 可能弹「USB 安装」确认框或被开发者选项拦截
