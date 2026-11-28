#!/usr/bin/env bash
# 抓取当前屏幕的无障碍节点，输出到 PC 端
# 用法：bash dump_nodes.sh
ADB="/c/Users/Administrator/AppData/Local/Android/Sdk/platform-tools/adb.exe"
export MSYS2_ARG_CONV_EXCL="*"
OUT="C:/Users/Administrator/AppData/Local/Temp/nodes_dump.txt"

# 通过 am broadcast 触发应用内的 dump 不可行（未注册 receiver），
# 改用 run-as 读取应用私有目录里的 node_dump.txt
"$ADB" shell run-as com.local.quizassist cat files/node_dump.txt > "$OUT" 2>/dev/null

if [ -s "$OUT" ]; then
  echo "=== 抓到 $(wc -l < "$OUT") 行节点数据 ==="
  head -60 "$OUT"
else
  echo "（尚未生成 dump：请在手机上打开 QuizAssist，切到目标页面，点「抓取当前页面节点（调试）」）"
fi
