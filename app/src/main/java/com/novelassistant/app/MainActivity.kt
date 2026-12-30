package com.novelassistant.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import java.nio.charset.Charset

/**
 * 小说助手主界面。
 *
 * 流程：选择 TXT → 自动识别编码 → 按章节拆分超长内容 → 直接覆盖原文件（文件名不变）。
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_OPEN_DOCUMENT = 1001

        /** 每段最大字数默认值，界面可改。 */
        private const val DEFAULT_LIMIT = 1500

        /** 编辑框预览上限，避免整本小说灌进 EditText 卡死界面。 */
        private const val PREVIEW_LIMIT = 20000
    }

    private lateinit var inputText: EditText
    private lateinit var outputText: EditText
    private lateinit var limitEdit: EditText
    private lateinit var statusText: TextView

    private var pickedUri: Uri? = null
    private var originalName: String = ""
    private var originalCharset: Charset = Charset.forName("UTF-8")
    private var originalCharsetName: String = "UTF-8"

    /** 完整原文；当文件过大时编辑框只显示预览，拆分仍使用完整内容。 */
    private var sourceFullText: String? = null
    private var sourceIsPreview = false

    /** 完整拆分结果；当结果过大时输出框只显示预览。 */
    private var resultFullText: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        inputText = findViewById(R.id.inputText)
        outputText = findViewById(R.id.outputText)
        limitEdit = findViewById(R.id.limitEdit)
        statusText = findViewById(R.id.statusText)

        statusText.text = "尚未选择文件"
        findViewById<TextView>(R.id.versionText).text = buildVersionText()

        findViewById<Button>(R.id.btnOpen).setOnClickListener {
            chooseFile()
        }

        findViewById<Button>(R.id.btnSplit).setOnClickListener {
            doSplit()
        }

        findViewById<Button>(R.id.btnOverwrite).setOnClickListener {
            val content = currentResult()
            if (content.isNullOrEmpty()) {
                toast("还没有拆分结果")
                return@setOnClickListener
            }
            confirmOverwrite(content)
        }

        findViewById<Button>(R.id.btnCopy).setOnClickListener {
            val content = currentResult()
            if (content.isNullOrEmpty()) {
                toast("还没有拆分结果")
                return@setOnClickListener
            }
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("txt", content))
            toast("已复制 ${content.length} 个字符")
        }
    }

    // ---------------- 选文件与读取 ----------------

    private fun chooseFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
        intent.addCategory(Intent.CATEGORY_OPENABLE)
        intent.type = "*/*"
        intent.addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
        startActivityForResult(intent, REQ_OPEN_DOCUMENT)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_OPEN_DOCUMENT || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        loadFile(uri)
    }

    private fun loadFile(uri: Uri) {
        pickedUri = uri

        try {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            // 部分来源不支持持久化授权，本次运行期间仍可读写
        }

        originalName = queryFileName(uri)
        toast("正在读取 $originalName …")

        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw RuntimeException("无法打开文件")

                val detected = EncodingUtils.detect(bytes)
                originalCharset = detected.charset
                originalCharsetName = detected.charsetName

                sourceFullText = detected.text
                resultFullText = null

                runOnUiThread {
                    fillSourcePreview(detected.text)
                    outputText.setText("")
                    statusText.text = buildStatusLine(
                        originalName,
                        detected.text.length,
                        originalCharsetName
                    )
                }
            } catch (e: Exception) {
                runOnUiThread { toast("读取失败：${e.message}") }
            }
        }.start()
    }

    // ---------------- 拆分 ----------------

    private fun doSplit() {
        val raw = currentSource()
        if (raw.isBlank()) {
            toast("请先选择 TXT 文件或粘贴文本")
            return
        }

        val input = limitEdit.text.toString().trim().toIntOrNull() ?: DEFAULT_LIMIT
        val limit = if (input <= 0) DEFAULT_LIMIT else input

        val button = findViewById<Button>(R.id.btnSplit)
        button.isEnabled = false
        toast("正在拆分…")

        Thread {
            try {
                val processed = TxtSplitter.processWithSegments(raw, limit)
                val result = processed.text
                val segments = processed.segments
                resultFullText = result

                runOnUiThread {
                    button.isEnabled = true
                    fillResultPreview(result)
                    statusText.text = buildStatusLine(
                        originalName,
                        raw.length,
                        originalCharsetName
                    ) + "\n拆分：$segments 段 ｜ 上限 $limit 字"
                    confirmOverwrite(result)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    button.isEnabled = true
                    toast("拆分失败：${e.message}")
                }
            }
        }.start()
    }

    /** 拆分对象：文件过大时用内存里的完整原文，否则用编辑框内容（允许手动粘贴）。 */
    private fun currentSource(): String {
        val full = sourceFullText
        return if (sourceIsPreview && full != null) full else inputText.text.toString()
    }

    /** 产出的完整结果，用于覆盖和复制。 */
    private fun currentResult(): String? {
        resultFullText?.let { return it }
        val text = outputText.text.toString()
        return if (text.isBlank()) null else text
    }

    // ---------------- 覆盖原文件 ----------------

    private fun confirmOverwrite(content: String) {
        val uri = pickedUri
        if (uri == null) {
            toast("没有选择源文件，无法覆盖")
            return
        }

        val name = if (originalName.isBlank()) "原文件" else originalName

        AlertDialog.Builder(this)
            .setTitle("直接替换原文件？")
            .setMessage(
                "拆分后的全部内容仍写回同一个文件。\n\n" +
                        "文件：$name\n" +
                        "文件名和位置不变\n" +
                        "写入编码：$originalCharsetName\n" +
                        "写入字符数：${content.length}\n\n" +
                        "此操作不可撤销，建议先备份一份。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("覆盖") { _, _ ->
                overwrite(uri, content, name)
            }
            .show()
    }

    private fun overwrite(uri: Uri, content: String, name: String) {
        Thread {
            try {
                // 结果已在内存中完整生成，才执行写入；"wt" 表示从头写入并清空原内容
                contentResolver.openOutputStream(uri, "wt")?.use { out ->
                    out.write(content.toByteArray(originalCharset))
                    out.flush()
                } ?: throw RuntimeException("无法打开文件写入，请重新选择文件")

                sourceFullText = content

                runOnUiThread {
                    fillSourcePreview(content)
                    outputText.setText("")
                    resultFullText = null
                    statusText.text = buildStatusLine(name, content.length, originalCharsetName)
                    toast("已直接替换：$name")
                }
            } catch (e: Exception) {
                runOnUiThread {
                    toast("写入失败：${e.message}，原文件可能未被修改")
                }
            }
        }.start()
    }

    // ---------------- 界面辅助 ----------------

    private fun fillSourcePreview(text: String) {
        if (text.length <= PREVIEW_LIMIT) {
            sourceIsPreview = false
            inputText.setText(text)
        } else {
            sourceIsPreview = true
            inputText.setText(
                text.substring(0, PREVIEW_LIMIT) +
                        "\n\n…（仅显示前 $PREVIEW_LIMIT 字符，实际拆分会处理完整全文）"
            )
        }
    }

    private fun fillResultPreview(text: String) {
        if (text.length <= PREVIEW_LIMIT) {
            outputText.setText(text)
        } else {
            outputText.setText(
                text.substring(0, PREVIEW_LIMIT) +
                        "\n\n…（仅显示前 $PREVIEW_LIMIT 字符，覆盖或复制使用完整结果）"
            )
        }
    }

    private fun buildStatusLine(name: String, chars: Int, encoding: String): String {
        val fileName = if (name.isBlank()) "（未命名）" else name
        return "文件：$fileName\n字数：$chars ｜ 编码：$encoding"
    }

    /** 界面底部显示当前安装包版本，方便确认装的是不是最新一次构建。 */
    private fun buildVersionText(): String {
        return try {
            val info = packageManager.getPackageInfo(packageName, 0)
            val versionCode = if (android.os.Build.VERSION.SDK_INT >= 28) {
                info.longVersionCode.toString()
            } else {
                info.versionCode.toString()
            }
            "版本 ${info.versionName}（build $versionCode）"
        } catch (e: Exception) {
            "版本未知"
        }
    }

    private fun queryFileName(uri: Uri): String {
        var result = ""
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) {
                        result = cursor.getString(index) ?: ""
                    }
                }
            }
        } catch (e: Exception) {
            // 拿不到文件名不影响读写
        }
        return result
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
