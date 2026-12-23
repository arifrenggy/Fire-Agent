package com.sandalwood.arifrenggy

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private fun copyText(ctx: Context, label: String, text: String) {
    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
}

/** Agent answer: rendered Markdown plus a copy button that copies the
 *  original Markdown text exactly as the model sent it. */
@Composable
fun AgentMessage(text: String) {
    val ctx = LocalContext.current
    var copied by remember(text) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1600)
            copied = false
        }
    }
    Column(Modifier.fillMaxWidth()) {
        MarkdownText(text)
        TextButton(
            onClick = {
                copyText(ctx, "jawaban agent", text)
                copied = true
            },
            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            modifier = Modifier.semantics {
                contentDescription = "Salin jawaban agent"
            },
        ) {
            Text(if (copied) "✓ Tersalin" else "⧉ Salin jawaban",
                color = Dim, fontSize = 13.sp)
        }
    }
}

@Composable
private fun InlineMarkdown(text: String, fontSize: Int = 16,
                           lineHeight: Int = 24, bold: Boolean = false) {
    val annotated = remember(text, bold) {
        buildAnnotatedString {
            Markdown.inline(text, bold = bold).forEach { part ->
                withStyle(
                    SpanStyle(
                        fontWeight = if (part.bold) FontWeight.Bold else null,
                        fontStyle = if (part.italic) FontStyle.Italic else null,
                        fontFamily = if (part.code) FontFamily.Monospace else null,
                        background = if (part.code) Bubble else Color.Transparent,
                        color = if (part.link != null) Accent else Color.Unspecified,
                        textDecoration = when {
                            part.strike -> TextDecoration.LineThrough
                            part.link != null -> TextDecoration.Underline
                            else -> null
                        },
                    )
                ) { append(part.text) }
            }
        }
    }
    Text(annotated, fontSize = fontSize.sp, lineHeight = lineHeight.sp)
}

@Composable
fun MarkdownText(source: String) {
    val blocks = remember(source) { Markdown.parse(source) }
    SelectionContainer {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            blocks.forEach { block ->
                when (block) {
                    is MarkdownBlock.Heading -> InlineMarkdown(
                        block.text,
                        fontSize = when (block.level) {
                            1 -> 24; 2 -> 21; 3 -> 19; else -> 17
                        },
                        lineHeight = when (block.level) {
                            1 -> 30; 2 -> 27; 3 -> 25; else -> 23
                        },
                        bold = true,
                    )
                    is MarkdownBlock.Paragraph -> InlineMarkdown(block.text)
                    is MarkdownBlock.ListItem -> Row(Modifier.fillMaxWidth()) {
                        Text(
                            block.number?.let { "$it." } ?: "•",
                            Modifier.width(30.dp),
                            fontSize = 16.sp, lineHeight = 24.sp,
                        )
                        Box(Modifier.weight(1f)) { InlineMarkdown(block.text) }
                    }
                    is MarkdownBlock.Quote -> Row(Modifier.fillMaxWidth()) {
                        Box(
                            Modifier.width(4.dp).height(28.dp)
                                .clip(RoundedCornerShape(2.dp)).background(Accent)
                        )
                        Spacer(Modifier.width(12.dp))
                        Box(Modifier.weight(1f)) { InlineMarkdown(block.text) }
                    }
                    is MarkdownBlock.Code -> Column {
                        if (block.language.isNotBlank()) {
                            Text(block.language, color = Dim, fontSize = 12.sp)
                            Spacer(Modifier.height(4.dp))
                        }
                        Box(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp)).background(Bubble)
                                .horizontalScroll(rememberScrollState())
                                .padding(14.dp)
                        ) {
                            Text(
                                block.text.ifBlank { " " },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp, lineHeight = 19.sp,
                            )
                        }
                    }
                    is MarkdownBlock.Table -> Box(
                        Modifier.fillMaxWidth()
                            .horizontalScroll(rememberScrollState())
                    ) {
                        Column(
                            Modifier.clip(RoundedCornerShape(14.dp))
                                .background(CardWhite)
                        ) {
                            Row(Modifier.background(Bubble)) {
                                block.headers.forEach { header ->
                                    Box(Modifier.width(150.dp).padding(10.dp)) {
                                        InlineMarkdown(header, 14, 20, bold = true)
                                    }
                                }
                            }
                            block.rows.forEach { row ->
                                HorizontalDivider(color = Line)
                                Row {
                                    row.forEach { cell ->
                                        Box(Modifier.width(150.dp).padding(10.dp)) {
                                            InlineMarkdown(cell, 14, 20)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    MarkdownBlock.Rule -> HorizontalDivider(color = Line)
                }
            }
        }
    }
}

private fun formatDate(millis: Long): String =
    if (millis <= 0) "" else SimpleDateFormat(
        "d MMM yyyy HH:mm", Locale("id", "ID")).format(Date(millis))

/**
 * Read-only explorer for /root/workspace. Listing and preview run off the
 * main thread; symlinks that leave the workspace are shown but never
 * opened, so this page cannot browse engine or credential files.
 */
@Composable
fun WorkspaceExplorer() {
    val ctx = LocalContext.current
    val root = remember { File(Engine.rootfs(ctx), "root/workspace") }
    var relativePath by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<WorkspaceEntry?>(null) }
    var entries by remember { mutableStateOf<List<WorkspaceEntry>>(emptyList()) }
    var preview by remember { mutableStateOf<FilePreview?>(null) }
    var loading by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(relativePath, refreshTick, selected?.relativePath) {
        loading = true
        val current = selected
        if (current == null) {
            entries = withContext(Dispatchers.IO) {
                root.mkdirs()
                WorkspaceFiles.list(root, relativePath)
            }
            preview = null
        } else {
            preview = withContext(Dispatchers.IO) {
                WorkspaceFiles.resolve(root, current.relativePath)
                    ?.let { WorkspaceFiles.preview(it) }
            }
        }
        loading = false
    }

    val ubuntuPath = "/root/workspace" +
        (selected?.relativePath ?: relativePath)
            .takeIf { it.isNotBlank() }?.let { "/$it" }.orEmpty()

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (selected != null || relativePath.isNotBlank()) {
                CircleButton("‹", "Kembali") {
                    if (selected != null) selected = null
                    else relativePath = relativePath.substringBeforeLast('/', "")
                }
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(selected?.name ?: "Workspace",
                    fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                Text(ubuntuPath, color = Dim, fontSize = 12.sp, maxLines = 1)
            }
            TextButton(onClick = { refreshTick++ }) { Text("Muat ulang") }
        }
        Spacer(Modifier.height(10.dp))

        val current = selected
        if (current != null) {
            Row {
                OutlinedButton(onClick = {
                    copyText(ctx, "jalur file", ubuntuPath)
                }) { Text("Salin jalur") }
                val shownPreview = preview
                if (shownPreview != null && !shownPreview.binary) {
                    Spacer(Modifier.width(10.dp))
                    Button(onClick = {
                        copyText(ctx, "isi file", shownPreview.text)
                    }) { Text("Salin isi") }
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "${WorkspaceFiles.formatSize(current.size)}" +
                    formatDate(current.modified)
                        .takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(),
                color = Dim, fontSize = 13.sp,
            )
            Spacer(Modifier.height(10.dp))
            when {
                loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        Modifier.size(18.dp), color = Dim, strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text("Membaca file…", color = Dim)
                }
                preview == null -> Text(
                    "File tidak bisa dibuka dari workspace.", color = Dim)
                preview!!.binary -> Text(
                    "File biner, pratinjau teks tidak ditampilkan. " +
                        "Agent tetap bisa mengolahnya lewat Terminal.",
                    color = Dim, lineHeight = 21.sp)
                else -> Column(Modifier.weight(1f)) {
                    if (preview!!.truncated) {
                        Text("Pratinjau 256 KB pertama dari file ini.",
                            color = Dim, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                    }
                    Box(
                        Modifier.weight(1f).fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp)).background(CardWhite)
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp)
                    ) {
                        SelectionContainer {
                            Text(
                                preview!!.text.ifBlank { "(file kosong)" },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp, lineHeight = 19.sp,
                            )
                        }
                    }
                }
            }
            return@Column
        }

        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    Modifier.size(18.dp), color = Dim, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Membaca folder…", color = Dim)
            }
        } else if (entries.isEmpty()) {
            Text(
                "Folder kosong. File hasil kerja agent di " +
                    "/root/workspace akan tampil di sini.",
                color = Dim, lineHeight = 21.sp,
            )
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                contentPadding = PaddingValues(bottom = 20.dp),
            ) {
                items(entries, key = { it.relativePath }) { entry ->
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(CardWhite)
                            .then(
                                if (entry.outsideWorkspace) Modifier
                                else Modifier.clickable {
                                    if (entry.directory) {
                                        relativePath = entry.relativePath
                                    } else {
                                        selected = entry
                                    }
                                }
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(if (entry.directory) "▣" else "▤",
                            Modifier.width(36.dp), fontSize = 19.sp)
                        Column(Modifier.weight(1f)) {
                            Text(entry.name, fontSize = 16.sp, maxLines = 1)
                            Text(
                                when {
                                    entry.outsideWorkspace ->
                                        "Tautan keluar workspace, tidak dibuka"
                                    entry.directory -> "Folder"
                                    else -> WorkspaceFiles.formatSize(entry.size) +
                                        formatDate(entry.modified)
                                            .takeIf { it.isNotBlank() }
                                            ?.let { " · $it" }.orEmpty()
                                },
                                color = Dim, fontSize = 12.sp, maxLines = 1,
                            )
                        }
                        if (!entry.outsideWorkspace) {
                            Text("›", color = Dim, fontSize = 22.sp)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The same fixed log file the agent can read for self-debugging. It
 * refreshes while open and shows the last 500 lines, copyable as-is.
 */
@Composable
fun AgentLogScreen(fileName: String = "agent.log",
                   title: String = "Log agent",
                   description: String =
                       "Agent bisa membaca file ini untuk debug sendiri. " +
                       "API key dan token disembunyikan sebelum ditulis.") {
    val ctx = LocalContext.current
    val logFile = remember(fileName) {
        File(Engine.rootfs(ctx), "root/.fire-agent/$fileName")
    }
    var lines by remember { mutableStateOf<List<String>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var refreshTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshTick) {
        while (true) {
            lines = withContext(Dispatchers.IO) {
                WorkspaceFiles.tailLines(logFile)
            }
            loading = false
            delay(3000)
        }
    }

    Column(
        Modifier.fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold)
                Text("/root/.fire-agent/$fileName",
                    color = Dim, fontSize = 12.sp)
            }
            TextButton(onClick = { refreshTick++ }) { Text("Muat ulang") }
        }
        Text(description, color = Dim, fontSize = 13.sp, lineHeight = 19.sp)
        Spacer(Modifier.height(12.dp))
        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(
                    Modifier.size(18.dp), color = Dim, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text("Membaca log…", color = Dim)
            }
        } else if (lines.isEmpty()) {
            Text(
                "Log belum ada. Log terisi saat mesin jalan dan agent bekerja.",
                color = Dim, lineHeight = 21.sp,
            )
        } else {
            LogPanel(lines, maxHeight = 560.dp)
        }
        Spacer(Modifier.height(24.dp))
    }
}
