package com.sdmu.zkz

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sdmu.guanlitong.plugin.PluginEntryDecl
import com.sdmu.guanlitong.plugin.PluginManifest
import com.sdmu.guanlitong.plugin.PluginModule
import com.sdmu.guanlitong.plugin.PluginPage
import com.sdmu.guanlitong.plugin.PluginPageContext
import com.sdmu.guanlitong.plugin.PluginPageDecl
import com.sdmu.guanlitong.plugin.PluginPageType
import kotlinx.coroutines.Dispatchers
import java.security.MessageDigest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 编译期内置插件：把 zkz_zw.py 的零宽字符补丁做成一个原生页。
 *
 * 只声明一个页面、一个功能入口；不注册小组件或账号页。
 */
class ZkzZwPluginModule : PluginModule {

    override fun manifest(): PluginManifest = PluginManifest(
        id = PLUGIN_ID,
        name = "打印助手",
        version = 3,
        apiVersion = com.sdmu.guanlitong.plugin.PLUGIN_API_VERSION,
        composeVersion = "2026.11.01",
        hostVersionConstraints = listOf("1-2"),
        pages = listOf(
            PluginPageDecl("main", "打印防加价", PluginPageType.NATIVE),
        ),
        entries = listOf(
            PluginEntryDecl(
                id = "zkz.main",
                pageId = "main",
                title = "打印防加价",
                subtitle = "全文字符打断 · 零宽处理",
                serviceId = PLUGIN_ID,
                // 宿主图标白名单里没有打印图标，用通用扩展图标；不需要改宿主代码。
                icon = "extension",
                quick = false,
            ),
        ),
    )

    override fun pages(): List<PluginPage> = listOf(
        PluginPage("main", "打印防加价", content = { ctx -> ZkzZwPage(ctx) }),
    )

    companion object {
        const val PLUGIN_ID = "zkz-zw"
    }
}

private class PickedPdf(
    val name: String,
    val inputHash: String,
    val originalSize: Long,
    val result: ZwPdfPatcher.Result,
)

private const val MAX_INPUT_BYTES = 64 * 1024 * 1024L

@Composable
private fun ZkzZwPage(ctx: PluginPageContext) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var picked by remember { mutableStateOf<PickedPdf?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            status = null
            picked = null
            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("无法读取所选文件")
                    if (bytes.size > MAX_INPUT_BYTES) {
                        error("PDF 超过 64 MB，暂时处理不了")
                    }
                    val result = ZwPdfPatcher.patch(bytes)
                    PickedPdf(
                        name = displayName(context, uri) ?: "document.pdf",
                        inputHash = sha1Hex(bytes),
                        originalSize = bytes.size.toLong(),
                        result = result,
                    )
                }
            }
            busy = false
            outcome.onSuccess { pdf ->
                picked = pdf
                if (pdf.result.patchedObjects == 0) {
                    error = "没有找到需要处理的文字层，可能是扫描件或文字已经转成图片。"
                } else {
                    status = "已处理 ${pdf.result.patchedObjects} 处字体映射"
                }
            }.onFailure {
                error = it.message ?: "处理失败"
            }
        }
    }

    val saver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/pdf")) { uri ->
        val current = picked ?: return@rememberLauncherForActivityResult
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            error = null
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(current.result.bytes)
                    } ?: error("无法写入所选位置")
                }
            }
            busy = false
            saved.onSuccess {
                status = "已保存，页面显示与原件一致"
                ctx.toast("已保存")
            }.onFailure {
                error = "保存失败：${it.message}"
            }
        }
    }

    fun save() {
        val current = picked ?: return
        val name = outputName(current.name, current.inputHash)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            scope.launch {
                busy = true
                error = null
                val outcome = withContext(Dispatchers.IO) {
                    runCatching { saveToDownloads(context, name, current.result.bytes) }
                }
                busy = false
                outcome.onSuccess {
                    status = "已保存到下载目录"
                    ctx.toast("已保存到下载")
                }.onFailure {
                    error = "保存失败：${it.message}"
                }
            }
        } else {
            // Android 10 以下没有分区存储，仍交给系统文件选择器。
            saver.launch(name)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            "用途",
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            "学校打印店的系统会把识别成「准考证」的文档按更高价格计费。" +
                "这里在 PDF 文字层里插入零宽字符，让打印系统提取不到「准考证」等关键词，" +
                "准考证就能按普通文档的价格打印，页面和打印结果都不变。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text(
            "选一份 PDF，会在文字层每个字符之间插入零宽字符；复制或识别出的文字不再连续，" +
                "「准考证」等关键词也就匹配不到。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Button(
            onClick = {
                picker.launch(arrayOf("application/pdf", "application/octet-stream"))
            },
            enabled = !busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Outlined.PictureAsPdf, contentDescription = null)
            Spacer(Modifier.width(8.dp))
            Text("选择 PDF")
        }

        if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }

        error?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        status?.let { message ->
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        picked?.let { pdf ->
            if (pdf.result.patchedObjects > 0) {
                OutlinedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.outlinedCardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            pdf.name,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "原文件 ${formatSize(pdf.originalSize)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(2.dp))
                        Button(
                            onClick = { save() },
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("保存为新 PDF")
                        }
                    }
                }
            }
        }

        Text(
            "只处理带文字层的 PDF；扫描件、图片型 PDF 没有可修改的字体映射。" +
                "输出名含敏感词时会自动改成 doc_all_xxxx.pdf，上传用这个文件即可。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
}.getOrNull()

/** Android 10+ 直接写入系统下载目录，避免部分 ROM 的文件选择器写入授权缺失。 */
private fun saveToDownloads(context: Context, name: String, bytes: ByteArray): String {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error("无法在下载目录创建文件")
    try {
        resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: error("无法写入下载目录")
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        resolver.update(uri, values, null, null)
    } catch (t: Throwable) {
        runCatching { resolver.delete(uri, null, null) }
        throw t
    }
    return name
}

private val RISKY_WORDS = listOf(
    "准考证", "准考", "考试", "四级", "六级", "英语", "笔试",
    "口语", "考研", "教资", "成考", "自考", "成绩", "报名", "资格", "证件",
)

/** 输出名：含敏感词时改成 `doc_all_xxxxxx.pdf`；否则保留 `原名_zw.pdf`。 */
internal fun outputName(inputName: String, inputHash: String): String {
    val stem = inputName.substringBeforeLast('.', inputName).ifBlank { "document" }
    return if (RISKY_WORDS.any { it in stem }) {
        "doc_all_${inputHash.take(6)}.pdf"
    } else {
        "${stem}_zw.pdf"
    }.let { safe ->
        if (RISKY_WORDS.any { it in safe }) "doc_all_${inputHash.take(6)}.pdf" else safe
    }
}

private fun sha1Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

private fun formatSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
    else -> String.format("%.1f MB", bytes / (1024.0 * 1024.0))
}