package app.syncchat.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.BitmapFactory
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Done
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.syncchat.data.Message
import app.syncchat.data.Messenger
import app.syncchat.data.Status
import app.syncchat.data.TIMER_OPTIONS
import app.syncchat.data.timerLabel
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(peer: String, m: Messenger, onBack: () -> Unit) {
    val contact by remember(peer) { m.db.contactFlow(peer) }.collectAsStateWithLifecycle(initialValue = null)
    val messages by remember(peer) { m.db.messagesFlow(peer) }.collectAsStateWithLifecycle(initialValue = emptyList())
    var text by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var timerMenu by remember { mutableStateOf(false) }
    var safety by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val snack = LocalSnack.current

    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri -> uri?.let { m.sendFile(peer, it) } }

    // Seeing the chat marks it read and starts disappearing-message countdowns.
    LaunchedEffect(messages.size) {
        withContext(Dispatchers.IO) {
            m.db.markRead(peer)
            m.db.startTimers(peer, System.currentTimeMillis())
        }
        if (messages.isNotEmpty()) listState.animateScrollToItem(0)
    }

    val c = contact
    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                title = {
                    Row(Modifier.clickable { safety = true }, verticalAlignment = Alignment.CenterVertically) {
                        Avatar(c?.name ?: "?", 36.dp)
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(c?.name ?: "", style = MaterialTheme.typography.titleMedium, maxLines = 1)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    if (c?.verified == true) Icons.Default.VerifiedUser else Icons.Default.Lock, null,
                                    Modifier.size(12.dp), tint = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    if (c?.verified == true) " Verified" else " End-to-end encrypted",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { timerMenu = true }) {
                            Icon(Icons.Default.Timer, "Disappearing messages",
                                tint = if ((c?.timerSec ?: 0) > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        DropdownMenu(timerMenu, { timerMenu = false }) {
                            Text("Disappearing messages", Modifier.padding(16.dp, 8.dp), style = MaterialTheme.typography.labelLarge)
                            TIMER_OPTIONS.forEach { sec ->
                                DropdownMenuItem(
                                    text = { Text(timerLabel(sec)) },
                                    trailingIcon = { if (c?.timerSec == sec) Icon(Icons.Default.Done, null) },
                                    onClick = { timerMenu = false; if (c?.timerSec != sec) m.setTimer(peer, sec) },
                                )
                            }
                        }
                    }
                    Box {
                        IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text("Safety number") }, onClick = { menu = false; safety = true })
                            DropdownMenuItem(text = { Text("Delete chat") }, onClick = { menu = false; confirmDelete = true })
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(top = pad.calculateTopPadding()).imePadding()) {
            if (c?.idChanged == true) {
                Surface(color = MaterialTheme.colorScheme.errorContainer, modifier = Modifier.fillMaxWidth().clickable { safety = true }) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Warning, null, tint = MaterialTheme.colorScheme.onErrorContainer)
                        Text(
                            "Your safety number with ${c.name} changed. They may have reinstalled or moved to a new phone. Tap to verify.",
                            Modifier.padding(start = 10.dp), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                reverseLayout = true,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                items(messages.asReversed(), key = { it.id }) { msg -> Bubble(msg, m) }
                item {
                    Text(
                        "🔒 Messages are end-to-end encrypted with the Signal Protocol. Not even the Sync server can read them.",
                        Modifier.fillMaxWidth().padding(24.dp, 12.dp),
                        textAlign = TextAlign.Center, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(8.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                IconButton(onClick = { pick.launch("*/*") }) { Icon(Icons.Default.AttachFile, "Attach") }
                OutlinedTextField(
                    text, { text = it },
                    Modifier.weight(1f).heightIn(max = 160.dp),
                    placeholder = { Text(if ((c?.timerSec ?: 0) > 0) "Disappearing message" else "Message") },
                    shape = RoundedCornerShape(24.dp),
                )
                IconButton(
                    enabled = text.isNotBlank(),
                    onClick = { m.sendText(peer, text.trim()); text = "" },
                ) { Icon(Icons.AutoMirrored.Filled.Send, "Send", tint = MaterialTheme.colorScheme.primary) }
            }
        }
    }

    if (safety) SafetyNumberDialog(peer, m) { safety = false }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete chat?") },
        text = { Text("All messages and files in this chat are removed from this phone.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; m.deleteChat(peer); onBack() }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(msg: Message, m: Messenger) {
    if (msg.status == Status.SYSTEM) {
        Text(
            msg.text, Modifier.fillMaxWidth().padding(vertical = 6.dp),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val bg = when {
        msg.status == Status.UNDECRYPTABLE -> MaterialTheme.colorScheme.errorContainer
        msg.out -> MaterialTheme.colorScheme.primaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    Box(Modifier.fillMaxWidth(), contentAlignment = if (msg.out) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp)).background(bg)
                .combinedClickable(
                    onClick = {
                        when {
                            msg.status == Status.FAILED -> m.retry(msg)
                            msg.filePath != null -> openFile(ctx, msg)
                        }
                    },
                    onLongClick = { menu = true },
                )
                .padding(if (msg.isImage && msg.filePath != null) 4.dp else 12.dp),
        ) {
            when {
                msg.fileName != null && msg.isImage && msg.filePath != null -> ImageThumb(msg.filePath)
                msg.fileName != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                    if (msg.filePath == null) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                    else Icon(Icons.Default.Description, null)
                    Column(Modifier.padding(start = 8.dp)) {
                        Text(msg.fileName, fontWeight = FontWeight.Medium, maxLines = 2)
                        Text(
                            (if (msg.filePath == null) "Downloading… " else "") + humanSize(msg.size),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
                else -> SelectionContainer { Text(msg.text, fontFamily = if (msg.status == Status.UNDECRYPTABLE) FontFamily.Default else null) }
            }
            Row(
                Modifier.align(Alignment.End).padding(top = 2.dp, end = if (msg.isImage && msg.filePath != null) 8.dp else 0.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (msg.expireSec > 0) Icon(Icons.Default.Timer, null, Modifier.size(11.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    " " + DateFormat.getTimeFormat(ctx).format(msg.ts),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (msg.out) {
                    val (icon, tint) = when (msg.status) {
                        Status.SENDING -> Icons.Default.Schedule to MaterialTheme.colorScheme.onSurfaceVariant
                        Status.FAILED -> Icons.Default.ErrorOutline to MaterialTheme.colorScheme.error
                        else -> Icons.Default.Done to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Icon(icon, null, Modifier.padding(start = 3.dp).size(13.dp), tint = tint)
                }
            }
            if (msg.status == Status.FAILED) Text("Not sent. Tap to retry.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Delete for me") }, onClick = { menu = false; m.deleteMessage(msg) })
            }
        }
    }
}

@Composable
private fun ImageThumb(path: String) {
    val img by produceState<ImageBitmap?>(null, path) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, o)
                var s = 1
                while (maxOf(o.outWidth, o.outHeight) / (s * 2) >= 900) s *= 2
                BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
            }.getOrNull()
        }
    }
    val b = img
    if (b == null) Box(Modifier.size(200.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    else Image(
        b, "Photo",
        Modifier.widthIn(max = 280.dp).heightIn(max = 360.dp).clip(RoundedCornerShape(14.dp)),
        contentScale = ContentScale.Fit,
    )
}

private fun openFile(ctx: android.content.Context, msg: Message) {
    val f = File(msg.filePath ?: return)
    // Share a copy with the real file name so the viewer app shows it properly.
    val share = File(ctx.cacheDir, "share").apply { deleteRecursively(); mkdirs() }
    val copy = File(share, msg.fileName ?: "file").also { f.copyTo(it, overwrite = true) }
    val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", copy)
    val i = Intent(Intent.ACTION_VIEW).setDataAndType(uri, msg.mime ?: "*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    try { ctx.startActivity(i) } catch (_: ActivityNotFoundException) {
        ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType(msg.mime ?: "*/*").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null))
    }
}

private fun humanSize(b: Long): String = when {
    b >= 1_048_576 -> "%.1f MB".format(b / 1_048_576.0)
    b >= 1024 -> "${b / 1024} KB"
    else -> "$b B"
}

@Composable
fun SafetyNumberDialog(peer: String, m: Messenger, onDismiss: () -> Unit) {
    val contact by remember(peer) { m.db.contactFlow(peer) }.collectAsStateWithLifecycle(initialValue = null)
    val number by produceState<String?>(null, peer) { value = withContext(Dispatchers.IO) { runCatching { m.safetyNumber(peer) }.getOrNull() } }
    val c = contact
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Safety number") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val n = number
                if (n == null) {
                    Text("Send or receive a message first. The safety number appears once you've exchanged keys.")
                } else {
                    Text(
                        "Compare this number with the one on ${c?.name ?: "their"} phone, in person or on a call. If they match, nobody is intercepting your chat.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        n.chunked(24).joinToString("\n"),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center,
                    )
                    if (c?.verified == true) Text("✓ You marked this contact as verified.", color = MaterialTheme.colorScheme.primary)
                }
            }
        },
        confirmButton = {
            if (number != null) {
                if (c?.verified == true) TextButton(onClick = { m.setVerified(peer, false); onDismiss() }) { Text("Clear verified") }
                else TextButton(onClick = { m.setVerified(peer, true); onDismiss() }) { Text("Mark as verified") }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
