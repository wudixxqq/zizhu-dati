#!/usr/bin/env bash
# 检测 QuizAssist 无障碍服务是否已启用
# 用法: bash check_a11y.sh
ADB="/c/Users/Administrator/AppData/Local/Android/Sdk/platform-tools/adb.exe"
export MSYS2_ARG_CONV_EXCL="*"

SVC="com.local.quizassist/com.local.quizassist.a11y.QuizAccessibilityService"
ENABLED=$("$ADB" shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
GLOBAL=$("$ADB" shell settings get secure accessibility_enabled 2>/dev/null | tr -d '\r')

echo "enabled_accessibility_services = $ENABLED"
echo "accessibility_enabled          = $GLOBAL"

if [[ "$ENABLED" == *"$SVC"* ]]; then
  echo "状态: ✅ 已启用 QuizAssist 无障碍服务"
  # 进一步确认服务已连接
  BOUND=$("$ADB" shell dumpsys accessibility 2>/dev/null | grep -c "com.local.quizassist")
  echo "dumpsys 中出现次数 = $BOUND"
  exit 0
else
  echo "状态: ❌ 未启用"
  echo ""
  echo "请在手机上操作："
  echo "  1. 打开 设置 → 无障碍 → 已下载的应用 → QuizAssist 练习辅助"
  echo "  2. 打开开关并允许"
  exit 1
fi
