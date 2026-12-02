package com.local.quizassist.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.local.quizassist.R
import com.local.quizassist.a11y.QuizAccessibilityService
import com.local.quizassist.data.db.QuestionBankDatabase
import com.local.quizassist.data.import.QuestionBankImporter
import com.local.quizassist.engine.RunLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M4 主界面：题库导入 + 无障碍服务引导 + 练习控制入口。
 *
 * 合规提示常驻显示，导入按钮使用 SAF 文件选择器（不申请存储权限）。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        /** 自动化测试入口：--ez autostart true 时自动触发「开始练习」 */
        const val EXTRA_AUTOSTART = "autostart"
    }

    private lateinit var bankStatus: TextView
    private lateinit var serviceStatus: TextView
    private lateinit var importButton: Button
    private lateinit var hint: TextView

    private val importLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) importBank(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        RunLog.init(applicationContext)

        bankStatus = findViewById(R.id.bank_status)
        serviceStatus = findViewById(R.id.service_status)
        importButton = findViewById(R.id.btn_import)
        hint = findViewById(R.id.hint)

        findViewById<Button>(R.id.btn_open_a11y_settings).setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        importButton.setOnClickListener {
            // SAF：xlsx 可能无扩展名，放开 MIME 过滤
            importLauncher.launch(arrayOf(
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "application/vnd.ms-excel",
                "application/octet-stream",
                "*/*"
            ))
        }
        findViewById<Button>(R.id.btn_start_practice).setOnClickListener {
            // 仅唤出控制面板；答题需用户在面板上手动点「开始」（2026-11-30 移除自动开始）
            startPractice(auto = false)
        }
        findViewById<Button>(R.id.btn_view_unmatched).setOnClickListener {
            startActivity(Intent(this, UnmatchedActivity::class.java))
        }
        // 节点抓取为调试专用入口：release（show_debug_tools=false）隐藏按钮且不绑定逻辑，
        // 正式版本中该功能对用户不可见、不可触发。
        val dumpButton = findViewById<Button>(R.id.btn_dump_nodes)
        if (resources.getBoolean(R.bool.show_debug_tools)) {
            dumpButton.setOnClickListener { dumpCurrentNodes() }
        } else {
            dumpButton.visibility = View.GONE
        }
        findViewById<Button>(R.id.btn_diagnose).setOnClickListener {
            shareDiagnostics()
        }

        // 自动化测试入口：adb shell am start -n com.local.quizassist/.ui.MainActivity --ez autostart true
        // 无人值守回归专用：唤出面板的同时直接启动主循环（普通用户点按钮不会自动开始）。
        if (intent?.getBooleanExtra(EXTRA_AUTOSTART, false) == true) {
            bankStatus.postDelayed({ startPractice(auto = true) }, 800)
        }
    }

    /**
     * 分享诊断报告：报告生成逻辑不变（Diagnostics.export 写入 files/diagnose.txt）。
     * P4 升级：附带最近一帧 OCR 原图的压缩 JPEG（diagnose_share.jpg），
     * 双文件走 ACTION_SEND_MULTIPLE；图片生成失败自动退回单 txt 流（原行为），
     * 分享主链路永不因附件失败而中断。
     */
    private fun shareDiagnostics() {
        RunLog.init(applicationContext)
        val result = runCatching {
            val file = Diagnostics.export(this)
            val txtUri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val jpgUri = runCatching { compressCaptureToJpeg()?.let {
                FileProvider.getUriForFile(this, "$packageName.fileprovider", it)
            } }.getOrNull()
            val uris = listOfNotNull(txtUri, jpgUri)
            Intent().apply {
                if (uris.size > 1) {
                    action = Intent.ACTION_SEND_MULTIPLE
                    type = "*/*"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                } else {
                    action = Intent.ACTION_SEND
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uris[0])
                }
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        result.onSuccess { share ->
            val chooser = Intent.createChooser(share, getString(R.string.share_diagnostics_title))
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(chooser)
        }.onFailure { e ->
            Toast.makeText(
                this,
                getString(R.string.share_failed, e.message ?: "未知错误"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /**
     * debug_capture.png → diagnose_share.jpg：长边 ≤1080、质量 60。
     * 原图缺失/解码失败返回 null（分享退回单 txt 流）。
     */
    private fun compressCaptureToJpeg(): java.io.File? {
        val src = java.io.File(filesDir, "debug_capture.png")
        if (!src.exists()) return null
        val bmp = android.graphics.BitmapFactory.decodeFile(src.absolutePath) ?: return null
        val out = java.io.File(filesDir, "diagnose_share.jpg")
        return try {
            val maxSide = maxOf(bmp.width, bmp.height)
            val scaled = if (maxSide > 1080) {
                val r = 1080f / maxSide
                android.graphics.Bitmap.createScaledBitmap(
                    bmp, (bmp.width * r).toInt().coerceAtLeast(1),
                    (bmp.height * r).toInt().coerceAtLeast(1), true
                )
            } else bmp
            out.outputStream().use {
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 60, it)
            }
            if (scaled !== bmp) scaled.recycle()
            out
        } catch (t: Throwable) {
            null
        } finally {
            bmp.recycle()
        }
    }

    /** 抓取当前屏幕的无障碍节点，落地到应用私有目录供 adb pull 分析 */
    private fun dumpCurrentNodes() {
        val service = QuizAccessibilityService.instance
        if (service == null) {
            Toast.makeText(this, R.string.service_off, Toast.LENGTH_SHORT).show()
            return
        }
        val path = service.dumpNodesForDebug()
        Toast.makeText(this, getString(R.string.dump_done, path), Toast.LENGTH_LONG).show()
    }

    /**
     * 启动练习：检查悬浮窗权限 → 启动前台服务显示控制面板。
     * auto=false（默认，用户点按钮）：只唤出面板，答题由面板「开始」手动触发；
     * auto=true（adb 回归）：唤出面板的同时直接启动主循环。
     */
    private fun startPractice(auto: Boolean = false) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.overlay_required, Toast.LENGTH_LONG).show()
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
            return
        }
        val diag = AccessibilityDiagnosis.diagnose(this)
        if (!diag.canStart) {
            AlertDialog.Builder(this)
                .setTitle(R.string.diagnose_title)
                .setMessage(AccessibilityDiagnosis.explain(diag))
                .setPositiveButton(R.string.btn_open_a11y_settings) { _, _ ->
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                .setNegativeButton(android.R.string.ok, null)
                .show()
            return
        }
        startForegroundService(
            Intent(this, PracticeService::class.java)
                .setAction(PracticeService.ACTION_START)
                .putExtra(PracticeService.EXTRA_AUTO, auto)
        )
        Toast.makeText(this, R.string.practice_started, Toast.LENGTH_SHORT).show()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        val diag = AccessibilityDiagnosis.diagnose(this)
        serviceStatus.text = when (diag.state) {
            AccessibilityDiagnosis.State.ACTIVE -> getString(R.string.service_on)
            AccessibilityDiagnosis.State.ENABLED_NOT_CONNECTED -> getString(R.string.service_connecting)
            AccessibilityDiagnosis.State.NOT_INSTALLED -> getString(R.string.service_missing)
            else -> getString(R.string.service_off)
        }
        // 受限时把诊断说明直接展示出来，避免用户只看到一句"请开启"
        if (diag.state == AccessibilityDiagnosis.State.NOT_ENABLED && diag.isSideloaded) {
            serviceStatus.text = getString(R.string.service_restricted)
            hint.text = AccessibilityDiagnosis.explain(diag)
        }

        lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) {
                runCatching { QuestionBankDatabase.get(applicationContext).questionDao().count() }
                    .getOrDefault(0)
            }
            bankStatus.text = if (count > 0) {
                getString(R.string.bank_loaded, count)
            } else {
                getString(R.string.bank_empty)
            }
            importButton.isEnabled = true
        }
    }

    private fun importBank(uri: Uri) {
        importButton.isEnabled = false
        importButton.text = getString(R.string.importing)
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val file = copyToCache(uri)
                    QuestionBankImporter(QuestionBankDatabase.get(applicationContext).questionDao())
                        .import(file)
                }
            }
            importButton.isEnabled = true
            importButton.text = getString(R.string.btn_import)
            result.onSuccess { report ->
                bankStatus.text = getString(
                    R.string.bank_imported,
                    report.imported, report.duplicates, report.skipped.size
                )
            }.onFailure { e ->
                bankStatus.text = getString(R.string.import_failed, e.message ?: "未知错误")
            }
        }
    }

    /** SAF 的 Uri 复制到缓存目录，Room 导入逻辑只认 File（导入器按内容嗅探 xlsx/明文） */
    private fun copyToCache(uri: Uri): java.io.File {
        // 保留原始文件名与扩展名，便于诊断（部分系统提供的 URI 没有扩展名）
        val rawName = queryName(uri) ?: "import_${System.currentTimeMillis()}"
        val safeName = rawName.replace(Regex("[^A-Za-z0-9._\\u4e00-\\u9fa5-]"), "_")
        val target = java.io.File(cacheDir, "import_${System.currentTimeMillis()}_$safeName")
        contentResolver.openInputStream(uri).use { input ->
            requireNotNull(input) { "无法读取所选文件" }
            target.outputStream().use { output -> input.copyTo(output) }
        }
        return target
    }

    private fun queryName(uri: Uri): String? =
        runCatching {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && c.moveToFirst()) c.getString(idx) else null
            }
        }.getOrNull()
}
