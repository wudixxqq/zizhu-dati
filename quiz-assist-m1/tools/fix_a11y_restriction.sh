#!/usr/bin/env bash
# ============================================================
# Android 14 侧载应用无障碍限制 —— 解除脚本
#
# 背景：Android 14 (API 34) 起，系统会禁用「侧载安装」(installer 非应用商店)
#       且声明了无障碍服务的应用，在 设置→无障碍 里显示
#       「出于安全考虑，此设置暂时不可用」。
#
# 本脚本用三种方式依次尝试解除：
#   1. device_config 放行（AOSP 层开关，需要系统权限，通常 shell 可写）
#   2. 改写 installer 为应用商店（让系统不再判定为侧载）
#   3. 复查状态
#
# 用法：bash fix_a11y_restriction.sh <apk路径>
# ============================================================
set -u
ADB="${ADB:-/c/Users/Administrator/AppData/Local/Android/Sdk/platform-tools/adb.exe}"
PKG="${PKG:-com.local.quizassist}"
SVC_CLASS="${SVC_CLASS:-com.local.quizassist.a11y.QuizAccessibilityService}"
export MSYS2_ARG_CONV_EXCL="*"

echo "=== 1. 放行 device_config（AOSP 侧载限制开关）==="
"$ADB" shell device_config put accessibility accessibility_restriction_allow_sideload true 2>&1 | head -3
VAL=$("$ADB" shell device_config get accessibility accessibility_restriction_allow_sideload 2>/dev/null | tr -d '\r')
echo "    accessibility_restriction_allow_sideload = ${VAL:-<未设置>}"

echo ""
echo "=== 2. 改写 installer 为应用商店 ==="
APK="${1:-}"
if [ -n "$APK" ] && [ -f "$APK" ]; then
  for INSTALLER in com.xiaomi.market com.android.vending com.tencent.qqpimsecure; do
    if "$ADB" shell pm list packages 2>/dev/null | grep -q "package:${INSTALLER}"; then
      echo "    尝试 installer=$INSTALLER"
      if "$ADB" install -r -i "$INSTALLER" "$APK" 2>&1 | tail -2 | grep -q Success; then
        echo "    ✓ 重装成功，installer 已改为 $INSTALLER"
        break
      fi
    fi
  done
  "$ADB" shell pm list packages -i 2>/dev/null | grep "$PKG"
else
  echo "    (未提供 APK 路径，跳过)"
fi

echo ""
echo "=== 3. 复查无障碍服务状态 ==="
ENABLED=$("$ADB" shell settings get secure enabled_accessibility_services 2>/dev/null | tr -d '\r')
GLOBAL=$("$ADB" shell settings get secure accessibility_enabled 2>/dev/null | tr -d '\r')
echo "    enabled_accessibility_services = ${ENABLED:-<null>}"
echo "    accessibility_enabled          = ${GLOBAL:-<null>}"

if [[ "$ENABLED" == *"$PKG"* ]]; then
  echo ""
  echo "✅ 无障碍服务已启用"
  BOUND=$("$ADB" shell dumpsys accessibility 2>/dev/null | grep -c "$PKG")
  echo "   dumpsys Bound services 中匹配数 = $BOUND"
else
  echo ""
  echo "⚠️  仍未启用。请在手机上操作："
  echo "   设置 → 更多设置 → 应用管理 → 找到本应用 → 允许受限制的服务"
  echo "   或 设置 → 无障碍 → 已下载的应用 → QuizAssist 练习辅助 → 打开开关"
fi
