package org.ninelym.togai.ui.account

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.launch
import org.ninelym.layla.auth.AuthState
import org.ninelym.layla.auth.BiometricPromptAuthenticator
import org.ninelym.togai.ui.ErrorText
import org.ninelym.togai.ui.ScreenContext
import org.ninelym.togai.ui.ScreenTopBar
import org.ninelym.togai.ui.SectionCard
import org.ninelym.togai.ui.findActivity
import org.ninelym.togai.ui.layla

/**
 * The account destination: local accounts, Google sign-in (Firebase), the biometric lock, and
 * cloud-sync setup (enable, server, passphrase, sync now).
 */
@Composable
fun AccountScreen(screen: ScreenContext) {
    val context = LocalContext.current
    val layla = remember { context.layla }
    val auth = layla.authService
    val sync = layla.cloudSyncService
    val scope = rememberCoroutineScope()
    val state by auth.authState.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var biometricLocked by remember { mutableStateOf(auth.biometricLockEnabled) }

    fun act(block: suspend () -> Result<*>) {
        busy = true
        message = null
        scope.launch {
            block().onFailure { message = it.message ?: it.javaClass.simpleName }
            biometricLocked = auth.biometricLockEnabled
            busy = false
        }
    }

    val googleLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        act { auth.completeGoogleSignIn(result.data) }
    }
    val activity = context.findActivity() as? FragmentActivity

    Scaffold(topBar = { ScreenTopBar("Account", screen) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ErrorText(message)
            when (val s = state) {
                is AuthState.Authenticated -> SectionCard("Signed in") {
                    Text("${s.user.name} (${s.user.email.ifBlank { "no email" }})")
                    Text(s.user.oauthProvider?.let { "Signed in with ${it.firebaseId}" } ?: "Local account on this device")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = !busy, onClick = { act { auth.refreshSession() } }) { Text("Refresh session") }
                        Button(enabled = !busy, onClick = { act { auth.signOut() } }) { Text("Sign out") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Biometric lock", Modifier.weight(1f))
                        Switch(checked = biometricLocked, enabled = !busy && activity != null, onCheckedChange = { on ->
                            if (on) act { auth.enableBiometricLock(BiometricPromptAuthenticator(activity!!)) }
                            else act { auth.disableBiometricLock() }
                        })
                    }
                    activity?.let { BiometricPromptAuthenticator.availabilityProblem(it) }?.let { ErrorText(it) }
                }
                AuthState.Locked -> SectionCard("Locked") {
                    Text("Your session is locked with biometrics.")
                    Button(enabled = !busy && activity != null, onClick = {
                        act { auth.authenticateWithBiometrics(BiometricPromptAuthenticator(activity!!)) }
                    }) { Text("Unlock") }
                    OutlinedButton(enabled = !busy, onClick = { act { auth.signOut() } }) { Text("Sign out instead") }
                }
                else -> SignInSection(
                    busy = busy,
                    googleProblem = auth.federatedSignInProblem(),
                    onLocal = { email, password, name, create ->
                        act { if (create) auth.signUp(email, password, name) else auth.signIn(email, password) }
                    },
                    onGoogle = {
                        auth.googleSignInIntent().fold(onSuccess = { googleLauncher.launch(it) }, onFailure = { message = it.message })
                    }
                )
            }
            SyncSection(layla, busy, onRun = ::act)
        }
    }
}

@Composable
private fun SignInSection(
    busy: Boolean,
    googleProblem: String?,
    onLocal: (email: String, password: String, name: String, create: Boolean) -> Unit,
    onGoogle: () -> Unit
) {
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    SectionCard("Sign in") {
        OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(name, { name = it }, label = { Text("Name (new account)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy, onClick = { onLocal(email.trim(), password, name, false) }) { Text("Sign in") }
            OutlinedButton(enabled = !busy && name.isNotBlank(), onClick = { onLocal(email.trim(), password, name.trim(), true) }) { Text("Create account") }
        }
    }
    SectionCard("Google") {
        Button(enabled = !busy && googleProblem == null, onClick = onGoogle) { Text("Sign in with Google") }
        ErrorText(googleProblem)
    }
}

@Composable
private fun SyncSection(layla: org.ninelym.layla.LaylaAssistant, busy: Boolean, onRun: (suspend () -> Result<*>) -> Unit) {
    val sync = layla.cloudSyncService
    val syncState by sync.syncState.collectAsState()
    val lastError by sync.lastError.collectAsState()
    val user by layla.authService.currentUser.collectAsState()
    val queue = layla.offlineSync?.syncState?.collectAsState()
    var enabled by remember { mutableStateOf(sync.isEnabled) }
    var server by remember { mutableStateOf(sync.serverUrl ?: "") }
    var passphrase by remember { mutableStateOf("") }
    SectionCard("Cloud sync") {
        Text("End-to-end encrypted: data is encrypted with a key derived from your sync passphrase before it leaves the device.")
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Sync enabled", Modifier.weight(1f))
            Switch(checked = enabled, onCheckedChange = { enabled = it; sync.setSyncEnabled(it) })
        }
        OutlinedTextField(server, { server = it }, label = { Text("Sync server URL (empty = Firebase Firestore)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedButton(enabled = !busy && enabled && user != null, onClick = {
            sync.setServerUrl(server)
            onRun { sync.initialize(user!!.id) }
        }) { Text("Connect") }
        if (user == null) Text("Sign in to connect sync.")
        OutlinedTextField(passphrase, { passphrase = it }, label = { Text("Sync passphrase") }, singleLine = true,
            visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(enabled = !busy && passphrase.length >= 8, onClick = { onRun { sync.unlock(passphrase).also { passphrase = "" } } }) { Text("Set passphrase") }
            OutlinedButton(enabled = !busy && sync.hasKey, onClick = {
                onRun {
                    sync.performFullSync().also { layla.offlineSync?.sync() }
                }
            }) { Text("Sync now") }
        }
        Text("State: $syncState" + (sync.backendName?.let { " via $it" } ?: ""))
        queue?.value?.let { Text("Queued changes: ${it.pendingCount}" + (it.error?.let { e -> " ($e)" } ?: "")) }
        ErrorText(lastError)
    }
}
