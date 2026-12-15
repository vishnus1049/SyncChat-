package app.syncchat

import android.Manifest
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import app.syncchat.crypto.Keys
import app.syncchat.data.Messenger
import app.syncchat.data.SyncWorker
import app.syncchat.ui.AuthScreen
import app.syncchat.ui.ChatScreen
import app.syncchat.ui.HomeScreen
import app.syncchat.ui.LocalSnack
import app.syncchat.ui.SyncTheme
import app.syncchat.ui.SettingsScreen
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseUser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        applyScreenshotBlock(this)
        setContent {
            SyncTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }

    override fun onStart() { super.onStart(); SyncWorker.foreground = true }
    override fun onStop() { super.onStop(); SyncWorker.foreground = false }
}

fun settings(ctx: Context) = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

/** Blocks screenshots and hides chat contents in the recent-apps view (on by default). */
fun applyScreenshotBlock(a: ComponentActivity) {
    if (settings(a).getBoolean("blockScreens", true)) a.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    else a.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
}

@Composable
fun App() {
    val ctx = LocalContext.current
    val configured = remember { FirebaseApp.getApps(ctx).isNotEmpty() }
    if (!configured) { NotConfigured(); return }

    val snack = remember { SnackbarHostState() }
    val auth = remember { FirebaseAuth.getInstance() }
    var user by remember { mutableStateOf(auth.currentUser) }
    var version by remember { mutableIntStateOf(0) }
    DisposableEffect(auth) {
        val l = FirebaseAuth.AuthStateListener { user = it.currentUser; version++ }
        auth.addAuthStateListener(l)
        onDispose { auth.removeAuthStateListener(l) }
    }

    CompositionLocalProvider(LocalSnack provides snack) {
        val u = user
        if (u == null) AuthScreen()
        else key(u.uid) { KeyGate(u, version) { version++ } }
    }
}

private enum class Phase { LOADING, READY, REPLACED, ERROR }

/** Makes sure this phone's keys are published before showing chats. */
@Composable
private fun KeyGate(user: FirebaseUser, version: Int, onUserChanged: () -> Unit) {
    val ctx = LocalContext.current
    val m = remember { Messenger.get(ctx) }
    val scope = rememberCoroutineScope()
    var phase by remember { mutableStateOf(Phase.LOADING) }
    var error by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }
    val email = user.email ?: ""
    val name = user.displayName?.takeIf { it.isNotBlank() } ?: email.substringBefore('@').ifBlank { "Me" }

    LaunchedEffect(user.uid, attempt) {
        // A brand-new email account gets its display name a moment after sign-up.
        if (user.displayName.isNullOrBlank()) { delay(1500); runCatching { user.reload().await() }; onUserChanged() }
        phase = Phase.LOADING
        phase = try {
            when (withContext(Dispatchers.IO) { m.keys.ensure(user.uid, email, name) }) {
                Keys.State.READY -> Phase.READY
                Keys.State.REPLACED_ELSEWHERE -> Phase.REPLACED
            }
        } catch (e: Exception) {
            error = e.localizedMessage ?: e.javaClass.simpleName
            Phase.ERROR
        }
    }

    when (phase) {
        Phase.LOADING -> Centered { CircularProgressIndicator(); Text("Setting up encryption keys…", Modifier.padding(top = 16.dp)) }
        Phase.ERROR -> Centered {
            Text("Couldn't reach the server", style = MaterialTheme.typography.titleLarge)
            Text(error, Modifier.padding(vertical = 12.dp))
            Button(onClick = { attempt++ }) { Text("Try again") }
        }
        Phase.REPLACED -> Centered {
            Text("Account in use on another phone", style = MaterialTheme.typography.titleLarge)
            Text(
                "Your account was set up on another phone after this one. Sync works on one phone at a time. " +
                    "Using it here creates new keys; chats on the other phone stop receiving messages.",
                Modifier.padding(vertical = 12.dp),
            )
            Button(onClick = {
                phase = Phase.LOADING
                scope.launch {
                    phase = try { withContext(Dispatchers.IO) { m.keys.register(user.uid, email, name) }; Phase.READY }
                    catch (e: Exception) { error = e.localizedMessage ?: "Failed"; Phase.ERROR }
                }
            }, Modifier.fillMaxWidth()) { Text("Use Sync on this phone") }
            OutlinedButton(onClick = { m.wipeLocal(); FirebaseAuth.getInstance().signOut() }, Modifier.fillMaxWidth()) { Text("Sign out") }
        }
        Phase.READY -> SignedIn(user, name, version, onUserChanged)
    }
}

@Composable
private fun SignedIn(user: FirebaseUser, myName: String, version: Int, onUserChanged: () -> Unit) {
    val ctx = LocalContext.current
    val m = remember { Messenger.get(ctx) }
    val snack = LocalSnack.current
    if (version < 0) return
    var openPeer by rememberSaveable { mutableStateOf<String?>(null) }
    var showSettings by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) { m.errors.collect { snack.showSnackbar(it) } }
    DisposableEffect(user.uid) {
        m.startListening()
        SyncWorker.schedule(ctx)
        onDispose { m.stopListening() }
    }
    // Disappearing-message sweeper.
    LaunchedEffect(Unit) {
        while (true) {
            val next = withContext(Dispatchers.IO) { m.sweep() }
            val wait = next?.let { it - System.currentTimeMillis() } ?: 60_000L
            delay(wait.coerceIn(500L, 60_000L))
        }
    }
    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS) }

    val peer = openPeer
    when {
        showSettings -> {
            BackHandler { showSettings = false }
            SettingsScreen(user, myName, m, onUserChanged, onBack = { showSettings = false })
        }
        peer != null -> {
            BackHandler { openPeer = null }
            ChatScreen(peer, m, onBack = { openPeer = null })
        }
        else -> HomeScreen(user, m, onOpen = { openPeer = it }, onSettings = { showSettings = true }, onUserChanged = onUserChanged)
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun NotConfigured() {
    Column(Modifier.fillMaxSize().systemBarsPadding().padding(28.dp), verticalArrangement = Arrangement.Center) {
        Text("Sync", style = MaterialTheme.typography.displaySmall, color = MaterialTheme.colorScheme.primary)
        Text(
            "This build has no Firebase config. Add the GOOGLE_SERVICES_JSON secret to the GitHub repo and rebuild.",
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(top = 12.dp),
        )
    }
}
