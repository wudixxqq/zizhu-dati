package com.local.quizassist

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.local.quizassist.core.model.QuestionType
import com.local.quizassist.engine.DiagnosticsSnapshot
import com.local.quizassist.engine.model.Point
import com.local.quizassist.engine.model.ScreenOption
import com.local.quizassist.engine.model.ScreenSnapshot
import com.local.quizassist.ui.Diagnostics
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 诊断报告结构回归（升级计划 P1~P3）：12 节齐全 + 新增节关键字段真实写入 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiagnosticsReportTest {

    @Test
    fun `报告包含全部12节且运行时快照与统计写入`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        DiagnosticsSnapshot.update(
            ScreenSnapshot(
                stem = "测试题干内容",
                type = QuestionType.SINGLE,
                options = listOf(ScreenOption(0, "选项甲", "A", "A.选项甲", Point(100, 800))),
                hasNextButton = true,
                isSubmitScreen = false,
                nextButtonCenter = Point(800, 1400)
            ),
            "OCR+ROI补齐"
        )

        val text = Diagnostics.export(context).readText()

        listOf(
            "---- 1. 系统信息 ----", "---- 2. 安装信息 ----", "---- 3. 无障碍服务状态 ----",
            "---- 4. 关键权限 ----", "---- 5. 前台服务 ----", "---- 6. 运行日志",
            "---- 7. 崩溃日志", "---- 8. 节点快照", "---- 9. 应用运行时状态 ----",
            "---- 10. 防御与救援统计", "---- 11. 最近一次采集快照 ----",
            "---- 12. 最近一帧 OCR 原始框"
        ).forEach { assertTrue("缺少节: $it", text.contains(it)) }

        // P1：真值与运行时状态
        assertTrue(text.contains("versionName:"))
        assertTrue(text.contains("versionCode:"))
        assertTrue(text.contains("构建类型:"))
        assertTrue(text.contains("前台服务运行中: false"))
        // P2：计数键存在
        assertTrue(text.contains("OCR兜底成功 ="))
        // P3：快照字段
        assertTrue(text.contains("来源=OCR+ROI补齐"))
        assertTrue(text.contains("「选项甲」@(100,800)"))
        assertTrue(text.contains("翻页按钮=(800,1400)"))
    }
}
