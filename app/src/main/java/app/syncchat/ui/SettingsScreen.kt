package app.syncchat.ui

import android.content.Intent
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.syncchat.applyScreenshotBlock
import app.syncchat.data.Messenger
import app.syncchat.data.SyncWorker
import app.syncchat.settings
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthRecentLoginRequiredException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.UserProfileChangeRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

const val SOURCE_URL = "https://github.com/vishnus1049/SyncChat-"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(user: FirebaseUser, myName: String, m: Messenger, onUserChanged: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val snack = LocalSnack.current
    var block by remember { mutableStateOf(settings(ctx).getBoolean("blockScreens", true)) }
    var rename by remember { mutableStateOf(false) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth().clickable { rename = true }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Avatar(myName, 56.dp)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(myName, style = MaterialTheme.typography.titleLarge)
                    Text(user.email ?: "", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Tap to change name", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                }
            }
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Block screenshots", fontWeight = FontWeight.Medium)
                    Text("Also hides chats in the recent-apps screen.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(block, { on ->
                    block = on
                    settings(ctx).edit().putBoolean("blockScreens", on).apply()
                    (ctx.findActivity() as? ComponentActivity)?.let(::applyScreenshotBlock)
                })
            }
            Item("Invite someone", "Share a link to Sync") {
                ctx.shareText("I'm on Sync, an end-to-end encrypted chat app. Get it here: $PLAY_LINK\nFind me by my email: ${user.email}")
            }
            Item("Source code", "Sync is open source (AGPL-3.0)") {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SOURCE_URL)))
            }
            HorizontalDivider()
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("How your privacy is protected", fontWeight = FontWeight.Medium)
                Text(
                    "• Messages and files are encrypted on this phone with the Signal Protocol (post-quantum PQXDH + Double Ratchet) and decrypted only on the recipient's phone.\n" +
                        "• The server only relays ciphertext and deletes it once delivered. It can see who messaged whom and when, but not what.\n" +
                        "• Your keys never leave this phone and aren't backed up. Signing out or reinstalling erases your chat history.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()
            Item("Sign out", "Erases all chats and keys from this phone") { confirmSignOut = true }
            Item("Delete account", "Removes your account and keys from Sync", danger = true) { confirmDelete = true }
        }
    }

    if (rename) {
        var name by remember { mutableStateOf(myName) }
        AlertDialog(
            onDismissRequest = { rename = false },
            title = { Text("Your name") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Shown to people you chat with") }) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    rename = false
                    scope.launch {
                        runCatching {
                            user.updateProfile(UserProfileChangeRequest.Builder().setDisplayName(name.trim()).build()).await()
                            user.reload().await()
                            withContext(Dispatchers.IO) { m.keys.ensure(user.uid, user.email ?: "", name.trim()) }
                        }.onFailure { snack.showSnackbar(it.localizedMessage ?: "Couldn't rename") }
                        onUserChanged()
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { rename = false }) { Text("Cancel") } },
        )
    }

    if (confirmSignOut) AlertDialog(
        onDismissRequest = { confirmSignOut = false },
        title = { Text("Sign out?") },
        text = { Text("All your chats, files and encryption keys are erased from this phone. Contacts will see your safety number change when you sign in again.") },
        confirmButton = {
            TextButton(onClick = {
                confirmSignOut = false
                SyncWorker.cancel(ctx)
                m.wipeLocal()
                FirebaseAuth.getInstance().signOut()
            }) { Text("Sign out") }
        },
        dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
    )

    if (confirmDelete) AlertDialog(
        onDismissRequest = { if (!busy) confirmDelete = false },
        title = { Text("Delete account?") },
        text = { Text("Your account, public keys and any undelivered messages are deleted from the server, and everything is erased from this phone. This can't be undone.") },
        confirmButton = {
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) { m.deleteServerData(user.email) }
                        user.delete().await()
                        SyncWorker.cancel(ctx)
                        m.wipeLocal()
                        FirebaseAuth.getInstance().signOut()
                    } catch (e: FirebaseAuthRecentLoginRequiredException) {
                        // Keys were removed from the server; re-publish them so the account keeps working.
                        runCatching { withContext(Dispatchers.IO) { m.keys.ensure(user.uid, user.email ?: "", myName) } }
                        snack.showSnackbar("For security, sign out and sign in again, then delete your account.")
                    } catch (e: Exception) {
                        snack.showSnackbar(e.localizedMessage ?: "Couldn't delete account")
                    }
                    busy = false
                    confirmDelete = false
                }
            }) { Text(if (busy) "Deleting…" else "Delete", color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = { confirmDelete = false }) { Text("Cancel") } },
    )
}

@Composable
private fun Item(title: String, subtitle: String, danger: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(16.dp)) {
        Text(title, fontWeight = FontWeight.Medium, color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
        Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
