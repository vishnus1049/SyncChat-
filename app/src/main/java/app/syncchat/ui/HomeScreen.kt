package app.syncchat.ui

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.syncchat.data.Contact
import app.syncchat.data.EMAIL_RE
import app.syncchat.data.Messenger
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    user: FirebaseUser,
    m: Messenger,
    onOpen: (String) -> Unit,
    onSettings: () -> Unit,
    onUserChanged: () -> Unit,
) {
    val contacts by remember { m.db.contactsFlow() }.collectAsStateWithLifecycle(initialValue = null)
    var adding by rememberSaveable { mutableStateOf(false) }
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sync", fontWeight = FontWeight.SemiBold) },
                actions = { IconButton(onClick = onSettings) { Icon(Icons.Default.Settings, "Settings") } },
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { adding = true },
                icon = { Icon(Icons.Default.Edit, null) },
                text = { Text("New chat") },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = pad.calculateTopPadding(), bottom = 96.dp)) {
            if (!user.isEmailVerified) {
                item {
                    Card(
                        Modifier.fillMaxWidth().padding(16.dp, 8.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    ) {
                        Column(Modifier.padding(16.dp)) {
                            Text("Verify your email", fontWeight = FontWeight.SemiBold)
                            Text(
                                "Others can find you by email only after you verify it. Check your inbox for the link.",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row {
                                TextButton(onClick = {
                                    scope.launch {
                                        runCatching { user.sendEmailVerification().await() }
                                            .onSuccess { snack.showSnackbar("Verification email sent") }
                                            .onFailure { snack.showSnackbar(it.localizedMessage ?: "Failed") }
                                    }
                                }) { Text("Resend") }
                                TextButton(onClick = {
                                    scope.launch { runCatching { user.reload().await() }; onUserChanged() }
                                }) { Text("I've verified") }
                            }
                        }
                    }
                }
            }
            val list = contacts
            if (list != null && list.isEmpty()) {
                item { EmptyState() }
            }
            items(list.orEmpty(), key = { it.uid }) { c -> ContactRow(c) { onOpen(c.uid) } }
        }
    }

    if (adding) NewChatDialog(
        onDismiss = { adding = false },
        onAdd = { email, done ->
            scope.launch {
                val r = runCatching { m.addContact(email) }
                done()
                r.onSuccess { uid ->
                    if (uid == null) {
                        snack.showSnackbar("No Sync account with that email yet. Invite them from Settings.")
                    } else { adding = false; onOpen(uid) }
                }.onFailure { snack.showSnackbar(it.localizedMessage ?: "Couldn't add") }
            }
        },
    )
}

@Composable
private fun EmptyState() {
    Column(Modifier.fillMaxWidth().padding(40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Default.Lock, null, Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(16.dp))
        Text("No chats yet", style = MaterialTheme.typography.titleMedium)
        Text(
            "Start a chat with someone's email. Messages are encrypted on this phone and can only be read on theirs.",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

@Composable
private fun ContactRow(c: Contact, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Avatar(c.name, 48.dp)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(c.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                if (c.idChanged) "⚠ Safety number changed" else c.lastText.ifBlank { c.email },
                style = MaterialTheme.typography.bodyMedium,
                color = if (c.idChanged) warnColor else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(
                DateUtils.getRelativeTimeSpanString(c.lastTs, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (c.unread > 0) {
                Spacer(Modifier.height(4.dp))
                Box(
                    Modifier.background(MaterialTheme.colorScheme.primary, CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                    contentAlignment = Alignment.Center,
                ) { Text("${c.unread}", color = MaterialTheme.colorScheme.onPrimary, style = MaterialTheme.typography.labelSmall) }
            } else Spacer(Modifier.width(1.dp))
        }
    }
}

@Composable
private fun NewChatDialog(onDismiss: () -> Unit, onAdd: (String, () -> Unit) -> Unit) {
    var email by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val valid = EMAIL_RE.matches(email.trim())
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New chat") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Enter the email they use for Sync.", style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    email, { email = it }, singleLine = true, label = { Text("Email") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !busy, onClick = { busy = true; onAdd(email.trim()) { busy = false } }) {
                Text(if (busy) "Looking up…" else "Start chat")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
