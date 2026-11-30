package com.folio.app

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable fun SyncScreen(s: Store) {
    val sync = s.sync
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(sync.url) }
    var anon by remember { mutableStateOf(sync.anon) }
    var email by remember { mutableStateOf(sync.email) }
    var password by remember { mutableStateOf("") }
    var msg by remember { mutableStateOf("") }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Sync keeps your phone and Mac in step. Supabase is only a mailbox: a change is uploaded, your other device downloads it, and it is then deleted from Supabase. Nothing stays there.",
            fontSize = 13.sp, color = Ink.copy(alpha = 0.7f))
        GlassCard(Modifier.fillMaxWidth(), RoundedCornerShape(14.dp)) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(sync.status, color = Gold)
                if (sync.lastSync > 0) Text("Last sync: ${fmt(sync.lastSync)}", fontSize = 12.sp, color = Ink.copy(alpha = 0.6f))
                if (sync.busy) Text("Syncing…", fontSize = 12.sp)
            }
        }
        if (!sync.configured) {
            OutlinedTextField(url, { url = it }, label = { Text("Supabase project URL") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(anon, { anon = it }, label = { Text("Supabase anon (public) key") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(email, { email = it }, label = { Text("Email") }, singleLine = true, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Password") }, singleLine = true, visualTransformation = PasswordVisualTransformation(),
                shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth())
            Button({
                scope.launch { msg = "Signing in…"; val err = sync.signIn(url, anon, email, password); msg = err ?: "Signed in. Sync starts automatically."; password = "" }
            }) { Text("Sign in") }
        } else {
            Text("Signed in as ${sync.email}", fontSize = 13.sp)
            Row(Modifier.horizontalScroll(rememberScrollState())) {
                Chip("Sync now") { scope.launch { sync.syncNow() } }
                Chip("Send everything to my other device") { scope.launch { msg = "Sending…"; sync.sendEverything(); msg = "" } }
                Chip("Clear server buffer") { scope.launch { msg = sync.clearBuffer() } }
                Chip("Sign out") { sync.signOut(); msg = "" }
            }
            if (sync.paused) Button({ sync.resumeAfterPause() }) { Text("Resume sync") }
            Text("Setting up a second device? Sign in there, then tap “Send everything to my other device” here once. Your phone and Mac are the only permanent copies, so keep making backups.",
                fontSize = 12.sp, color = Ink.copy(alpha = 0.6f))
        }
        if (msg.isNotBlank()) Text(msg, color = if (msg.startsWith("Sign-in failed") || msg.startsWith("Could not")) Color(0xFFE57373) else Gold, fontSize = 13.sp)
    }
}
