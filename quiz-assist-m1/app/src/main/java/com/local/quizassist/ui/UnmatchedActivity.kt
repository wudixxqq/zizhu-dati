package com.local.quizassist.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.local.quizassist.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * M4 未收录题管理：查看题库未覆盖的题干，可导出为纯文本供人工补充进题库。
 */
class UnmatchedActivity : AppCompatActivity() {

    private lateinit var content: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_unmatched)
        content = findViewById(R.id.unmatched_content)

        findViewById<Button>(R.id.btn_refresh).setOnClickListener { refresh() }
        findViewById<Button>(R.id.btn_export).setOnClickListener { export() }
        findViewById<Button>(R.id.btn_clear).setOnClickListener {
            UnmatchedLog.clear(this)
            refresh()
        }

        refresh()
    }

    private fun refresh() {
        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) { UnmatchedLog.readAll(this@UnmatchedActivity) }
            content.text = if (lines.isEmpty()) {
                getString(R.string.unmatched_empty)
            } else {
                lines.joinToString("\n")
            }
        }
    }

    /** 导出到应用目录并用系统分享（需用户主动触发） */
    private fun export() {
        val lines = UnmatchedLog.readAll(this)
        if (lines.isEmpty()) {
            content.text = getString(R.string.unmatched_empty)
            return
        }
        val file = File(cacheDir, "unmatched_questions.txt")
        file.writeText(lines.joinToString("\n"))
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.unmatched_export)))
    }
}
