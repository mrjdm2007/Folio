package com.folio.app

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Sync through Supabase, used only as a temporary mailbox.
 *
 * A change made on one device is written to Supabase as an "event" addressed to every other device. Each device downloads
 * the events addressed to it, saves them, and only then deletes them from Supabase. Attachments travel the same way through
 * a private storage bucket and are deleted as soon as they have been downloaded. Nothing stays on the server once every
 * device has picked its changes up. The only permanent copies are the ones on your own devices.
 */
class SyncEngine(private val s: Store, private val app: Application) {
    private val j = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val sp = app.getSharedPreferences("folio_sync", Context.MODE_PRIVATE)
    private val stateFile = File(app.filesDir, "sync_state.json")
    private val mutex = Mutex()
    private var debounce: Job? = null

    var status by mutableStateOf(if (sp.getString("refresh", "").isNullOrBlank()) "Not set up yet" else "Ready")
    var busy by mutableStateOf(false); private set
    var lastSync by mutableStateOf(0L); private set
    var paused by mutableStateOf(false); private set

    // connection settings (the password is never stored, only the session tokens)
    var url: String get() = sp.getString("url", "") ?: ""; set(v) { sp.edit().putString("url", v).apply() }
    var anon: String get() = sp.getString("anon", "") ?: ""; set(v) { sp.edit().putString("anon", v).apply() }
    var email: String get() = sp.getString("email", "") ?: ""; set(v) { sp.edit().putString("email", v).apply() }
    private var access: String get() = sp.getString("access", "") ?: ""; set(v) { sp.edit().putString("access", v).apply() }
    private var refresh: String get() = sp.getString("refresh", "") ?: ""; set(v) { sp.edit().putString("refresh", v).apply() }
    private var expiresAt: Long get() = sp.getLong("expiresAt", 0L); set(v) { sp.edit().putLong("expiresAt", v).apply() }
    private var userId: String get() = sp.getString("uid", "") ?: ""; set(v) { sp.edit().putString("uid", v).apply() }
    val deviceId: String = sp.getString("device", null) ?: uid().also { sp.edit().putString("device", it).apply() }
    val configured: Boolean get() = url.isNotBlank() && anon.isNotBlank() && refresh.isNotBlank()

    // what we last sent or received for every item, so only real changes are sent
    private val hashes = HashMap<String, String>()
    private val processed = HashSet<Long>()
    private val filesSent = HashSet<String>()
    private var allowMassDelete = false

    init { loadState() }

    // ---------------- local bookkeeping ----------------
    private fun sha(x: String): String = MessageDigest.getInstance("SHA-256").digest(x.toByteArray()).joinToString("") { "%02x".format(it) }
    private inline fun <reified T> enc(x: T): String = j.encodeToString(x)

    private fun loadState() {
        runCatching {
            if (!stateFile.exists()) return
            val o = JSONObject(stateFile.readText())
            o.optJSONObject("hashes")?.let { h -> h.keys().forEach { k -> hashes[k] = h.getString(k) } }
            o.optJSONArray("processed")?.let { a -> for (i in 0 until a.length()) processed.add(a.getLong(i)) }
            o.optJSONArray("filesSent")?.let { a -> for (i in 0 until a.length()) filesSent.add(a.getString(i)) }
        }
    }
    private fun saveState() {
        val o = JSONObject()
        o.put("hashes", JSONObject(hashes as Map<*, *>)); o.put("processed", JSONArray(processed.toList())); o.put("filesSent", JSONArray(filesSent.toList()))
        val tmp = File(stateFile.path + ".tmp"); tmp.writeText(o.toString()); tmp.renameTo(stateFile)
    }

    /** Scroll position and revision history stay on each device, so they never trigger a send. */
    private fun syncForm(n: Node): Node = n.copy(history = emptyList(), readPos = 0)
    private val keepDirty = HashSet<String>()

    /** Every syncable item in the notebook, as key to JSON text. */
    private fun entities(d: Data): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        d.nodes.forEach { m["node|${it.id}"] = enc(syncForm(it)) }
        d.cards.forEach { m["card|${it.id}"] = enc(it) }
        d.questions.forEach { m["question|${it.id}"] = enc(it) }
        d.exams.forEach { m["exam|${it.id}"] = enc(it) }
        d.formulas.forEach { m["formula|${it.id}"] = enc(it) }
        d.todos.forEach { m["todo|${it.id}"] = enc(it) }
        d.annotations.forEach { m["ann|${it.id}"] = enc(it) }
        d.sessions.forEach { m["session|${it.time}|${it.subject}|${it.minutes}"] = enc(it) }
        d.graphs.forEach { m["graph|$it"] = JSONObject().put("v", it).toString() }
        d.texts.forEach { (k, v) -> m["text|$k"] = JSONObject().put("v", v).toString() }
        d.reviewLog.forEach { (k, v) -> m["log|$k"] = JSONObject().put("v", v).toString() }
        m["settings|app"] = JSONObject().put("dailyGoal", d.dailyGoal).put("userName", d.userName).put("nameAsked", d.nameAsked).toString()
        return m
    }

    // ---------------- HTTP ----------------
    private fun call(method: String, path: String, body: ByteArray? = null, extra: Map<String, String> = emptyMap(), auth: Boolean = true): Pair<Int, ByteArray> {
        val c = URL(url.trimEnd('/') + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = method; c.connectTimeout = 15_000; c.readTimeout = 60_000
            c.setRequestProperty("apikey", anon)
            if (auth) c.setRequestProperty("Authorization", "Bearer " + token())
            extra.forEach { (k, v) -> c.setRequestProperty(k, v) }
            if (body != null) { c.setRequestProperty("Content-Type", "application/json"); c.doOutput = true; c.outputStream.use { it.write(body) } }
            val code = c.responseCode
            return code to ((if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes() } ?: ByteArray(0))
        } finally { c.disconnect() }
    }

    private fun token(): String {
        if (access.isNotBlank() && System.currentTimeMillis() < expiresAt - 60_000) return access
        val (code, resp) = call("POST", "/auth/v1/token?grant_type=refresh_token", JSONObject().put("refresh_token", refresh).toString().toByteArray(), auth = false)
        if (code !in 200..299) throw IllegalStateException("Your sync session expired. Sign in again in More > Sync.")
        saveTokens(JSONObject(String(resp)))
        return access
    }
    private fun saveTokens(o: JSONObject) {
        access = o.getString("access_token"); refresh = o.getString("refresh_token")
        expiresAt = System.currentTimeMillis() + o.optLong("expires_in", 3600) * 1000
        o.optJSONObject("user")?.optString("id")?.takeIf { it.isNotBlank() }?.let { userId = it }
    }
    private fun failure(code: Int, body: ByteArray): String {
        val msg = runCatching { JSONObject(String(body)).let { it.optString("message").ifBlank { it.optString("error_description").ifBlank { it.optString("msg") } } } }.getOrDefault("")
        return "HTTP $code${if (msg.isBlank()) "" else ": $msg"}"
    }

    private fun upload(path: String, f: File): Boolean {          // streamed, so large files do not fill the phone's memory
        val c = URL(url.trimEnd('/') + "/storage/v1/object/buffer/" + path).openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"; c.doOutput = true; c.connectTimeout = 15_000; c.readTimeout = 180_000
            c.setRequestProperty("apikey", anon); c.setRequestProperty("Authorization", "Bearer " + token())
            c.setRequestProperty("Content-Type", "application/octet-stream"); c.setRequestProperty("x-upsert", "true")
            c.setFixedLengthStreamingMode(f.length())
            f.inputStream().use { i -> c.outputStream.use { o -> i.copyTo(o) } }
            return c.responseCode in 200..299
        } finally { c.disconnect() }
    }
    private fun download(path: String, dest: File): Int {
        val c = URL(url.trimEnd('/') + "/storage/v1/object/authenticated/buffer/" + path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 15_000; c.readTimeout = 180_000
            c.setRequestProperty("apikey", anon); c.setRequestProperty("Authorization", "Bearer " + token())
            val code = c.responseCode
            if (code in 200..299) { val tmp = File(dest.path + ".part"); c.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }; tmp.renameTo(dest) }
            return code
        } finally { c.disconnect() }
    }

    // ---------------- sign in ----------------
    /** Returns an error message, or null on success. */
    suspend fun signIn(urlIn: String, anonIn: String, emailIn: String, password: String): String? = withContext(Dispatchers.IO) {
        try {
            url = urlIn.trim().trimEnd('/'); anon = anonIn.trim(); email = emailIn.trim()
            val (code, resp) = call("POST", "/auth/v1/token?grant_type=password", JSONObject().put("email", email).put("password", password).toString().toByteArray(), auth = false)
            if (code !in 200..299) return@withContext "Sign-in failed (${failure(code, resp)})"
            saveTokens(JSONObject(String(resp)))
            val (c2, r2) = call("POST", "/rest/v1/devices?on_conflict=user_id,device_id",
                JSONObject().put("device_id", deviceId).put("name", "Android (${Build.MODEL})").toString().toByteArray(),
                mapOf("Prefer" to "resolution=merge-duplicates,return=minimal"))
            if (c2 !in 200..299) return@withContext "Signed in, but the database is not set up yet (${failure(c2, r2)}). Run the setup SQL first."
            // current notes count as already in step; use "Send everything" to copy them to another device
            hashes.clear(); entities(s.data).forEach { (k, v) -> hashes[k] = sha(v) }; processed.clear(); saveState()
            status = "Signed in"; null
        } catch (e: Exception) { "Could not connect: ${e.message}" }
    }
    fun signOut() {
        access = ""; refresh = ""; expiresAt = 0; status = "Signed out"
    }

    // ---------------- scheduling ----------------
    fun start() {
        s.viewModelScope.launch { while (true) { delay(30_000); if (configured && !paused) syncNow() } }
    }
    /** Called whenever the notebook is saved; sends the change a few seconds later. */
    fun changed() {
        if (!configured || paused) return
        debounce?.cancel()
        debounce = s.viewModelScope.launch { delay(4_000); s.viewModelScope.launch { syncNow() } }   // a separate job, so a new edit cannot cancel a sync in progress
    }

    suspend fun syncNow(seed: Boolean = false) {
        if (!configured || !mutex.tryLock()) return
        busy = true
        try {
            withContext(Dispatchers.IO) {
                val got = pull()
                val sent = push(seed)
                withContext(Dispatchers.Main) {
                    lastSync = System.currentTimeMillis()
                    if (!paused) status = if (got == 0 && sent == 0) "Up to date" else "Synced · received $got, sent $sent"
                }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: java.io.IOException) { status = "Offline. Changes will be sent when you are back online."
        } catch (e: Exception) { status = "Sync problem: ${e.message}"
        } finally { busy = false; mutex.unlock() }
    }

    /** Copies every note to the other devices once. Use it when setting up a second device. */
    suspend fun sendEverything() = syncNow(seed = true)
    fun resumeAfterPause() { allowMassDelete = true; paused = false; s.viewModelScope.launch { syncNow() } }

    /** Removes anything still waiting on the server (for example for a device you no longer use). */
    suspend fun clearBuffer(): String = withContext(Dispatchers.IO) {
        try {
            val (code, body) = call("DELETE", "/rest/v1/sync_events?seq=gt.0")
            if (code in 200..299) "Buffer cleared" else "Could not clear it (${failure(code, body)})"
        } catch (e: Exception) { "Could not clear it: ${e.message}" }
    }

    // ---------------- receive ----------------
    private suspend fun pull(): Int {
        var total = 0
        repeat(40) {
            val (code, body) = call("GET", "/rest/v1/sync_events?to_device=eq.$deviceId&order=seq.asc&limit=60&select=seq,kind,op,entity_id,payload,file_path")
            if (code !in 200..299) throw IllegalStateException(failure(code, body))
            val arr = JSONArray(String(body))
            if (arr.length() == 0) return total
            val evs = (0 until arr.length()).map { arr.getJSONObject(it) }
            for (e in evs) {                       // attachments first, so notes never point at a missing file
                if (e.getString("kind") == "file" && e.getString("op") == "put" && e.getLong("seq") !in processed) {
                    val name = e.getString("entity_id").replace("/", "_")
                    val path = e.getString("file_path")
                    val c = download(path, s.attachmentFile(name))
                    if (c in 200..299 || c == 404) call("DELETE", "/storage/v1/object/buffer/$path")
                    else throw IllegalStateException("Could not download a file (HTTP $c)")
                }
            }
            val newest = LinkedHashMap<String, JSONObject>()
            evs.filter { it.getLong("seq") !in processed && it.getString("kind") != "file" }
                .forEach { newest["${it.getString("kind")}|${it.getString("entity_id")}"] = it }      // only the newest change per item matters
            val fresh = newest.values.toList()
            val touched = LinkedHashSet<String>()
            var unreadable = 0
            withContext(Dispatchers.Main) {        // applied in one step, so it can never clash with what you are typing
                s.applyRemote { cur ->
                    var d = cur
                    for (e in fresh) {
                        val kind = e.getString("kind"); val id = e.getString("entity_id")
                        d = try {
                            if (e.getString("op") == "del") applyDelete(d, kind, id) else e.optJSONObject("payload")?.let { applyPut(d, kind, id, it) } ?: d
                        } catch (ex: Exception) { unreadable++; d }
                        touched.add("$kind|$id")
                    }
                    val ents = entities(d)
                    touched.forEach { k -> if (k !in keepDirty) { ents[k]?.let { v -> hashes[k] = sha(v) } ?: hashes.remove(k) } }
                    keepDirty.clear()
                    d
                }
            }
            evs.forEach { processed.add(it.getLong("seq")) }
            saveState()
            s.flush()                              // safely on disk before anything is removed from the server
            val seqs = evs.joinToString(",") { it.getLong("seq").toString() }
            val (dc, db) = call("DELETE", "/rest/v1/sync_events?seq=in.($seqs)")
            if (dc !in 200..299) throw IllegalStateException(failure(dc, db))
            evs.forEach { processed.remove(it.getLong("seq")) }
            saveState()
            total += evs.size
            if (unreadable > 0) status = "$unreadable change(s) could not be read. Update Folio on both devices."
        }
        return total
    }

    private fun <T> upsert(l: List<T>, x: T, same: (T) -> Boolean): List<T> = if (l.any(same)) l.map { if (same(it)) x else it } else l + x

    private fun applyPut(d: Data, kind: String, id: String, p: JSONObject): Data {
        val text = p.toString()
        return when (kind) {
            "node" -> {
                val inc0 = j.decodeFromString<Node>(text)
                val local = d.nodes.firstOrNull { it.id == inc0.id }
                if (local == null) d.copy(nodes = d.nodes + inc0)
                else {
                    val inc = inc0.copy(history = local.history, readPos = local.readPos)     // keep my own history and position
                    val mine = enc(syncForm(local))
                    when {
                        mine == enc(syncForm(inc)) -> d
                        hashes["node|${inc.id}"] == sha(mine) ->                       // I have no unsent edits: take theirs unless it is older
                            if (inc.updated >= local.updated) d.copy(nodes = d.nodes.map { if (it.id == inc.id) inc else it }) else d
                        local.updated >= inc.updated -> {                              // both sides edited it: the newer stays, the older is kept as a copy
                            keepDirty.add("node|${inc.id}")                            // my version has still not been sent
                            d.copy(nodes = d.nodes + inc0.copy(id = uid(), title = inc0.title + " (conflict copy)"))
                        }
                        else -> d.copy(nodes = d.nodes.map { if (it.id == inc.id) inc else it } + local.copy(id = uid(), title = local.title + " (conflict copy)"))
                    }
                }
            }
            "card" -> j.decodeFromString<Flash>(text).let { x -> d.copy(cards = upsert(d.cards, x) { it.id == x.id }) }
            "question" -> j.decodeFromString<Question>(text).let { x -> d.copy(questions = upsert(d.questions, x) { it.id == x.id }) }
            "exam" -> j.decodeFromString<Exam>(text).let { x -> d.copy(exams = upsert(d.exams, x) { it.id == x.id }) }
            "formula" -> j.decodeFromString<Formula>(text).let { x -> d.copy(formulas = upsert(d.formulas, x) { it.id == x.id }) }
            "todo" -> j.decodeFromString<Todo>(text).let { x -> d.copy(todos = upsert(d.todos, x) { it.id == x.id }) }
            "ann" -> j.decodeFromString<Ann>(text).let { x -> d.copy(annotations = upsert(d.annotations, x) { it.id == x.id }) }
            "session" -> j.decodeFromString<Session>(text).let { x -> if (d.sessions.contains(x)) d else d.copy(sessions = d.sessions + x) }
            "graph" -> p.getString("v").let { g -> if (g in d.graphs) d else d.copy(graphs = d.graphs + g) }
            "text" -> d.copy(texts = d.texts + (id to p.getString("v")))
            "log" -> d.copy(reviewLog = d.reviewLog + (id to maxOf(p.getInt("v"), d.reviewLog[id] ?: 0)))
            "settings" -> d.copy(dailyGoal = p.optInt("dailyGoal", d.dailyGoal), userName = p.optString("userName", d.userName), nameAsked = p.optBoolean("nameAsked", d.nameAsked))
            else -> d
        }
    }
    private fun applyDelete(d: Data, kind: String, id: String): Data = when (kind) {
        "node" -> d.copy(nodes = d.nodes.filter { it.id != id })
        "card" -> d.copy(cards = d.cards.filter { it.id != id })
        "question" -> d.copy(questions = d.questions.filter { it.id != id })
        "exam" -> d.copy(exams = d.exams.filter { it.id != id })
        "formula" -> d.copy(formulas = d.formulas.filter { it.id != id })
        "todo" -> d.copy(todos = d.todos.filter { it.id != id })
        "ann" -> d.copy(annotations = d.annotations.filter { it.id != id })
        "session" -> d.copy(sessions = d.sessions.filter { "${it.time}|${it.subject}|${it.minutes}" != id })
        "graph" -> d.copy(graphs = d.graphs - id)
        "text" -> d.copy(texts = d.texts - id)
        "log" -> d.copy(reviewLog = d.reviewLog - id)
        else -> d
    }

    // ---------------- send ----------------
    private fun targets(): List<String> {
        val (code, body) = call("GET", "/rest/v1/devices?select=device_id")
        if (code !in 200..299) throw IllegalStateException(failure(code, body))
        val a = JSONArray(String(body))
        return (0 until a.length()).map { a.getJSONObject(it).getString("device_id") }.filter { it != deviceId }
    }

    private fun push(seed: Boolean): Int {
        val targets = targets()
        if (targets.isEmpty()) { if (!paused) status = "Signed in. Sign in on your other device to start syncing."; return 0 }
        val snap = s.data
        val cur = entities(snap)
        val changed = cur.filter { (k, v) -> seed || hashes[k] != sha(v) }
        val removed = if (seed) emptyList() else hashes.keys.filter { it !in cur }
        if (changed.isEmpty() && removed.isEmpty()) return 0
        if (!allowMassDelete && removed.size > 20 && removed.size > hashes.size * 0.3) {
            paused = true
            status = "Paused: ${removed.size} items look deleted. If that is right, tap Resume. Otherwise restore them first."
            return 0
        }
        allowMassDelete = false
        // attachments used by the notes being sent
        val names = snap.nodes.filter { n -> "node|${n.id}" in changed }.flatMap { it.blocks }.filter { it.type == "image" || it.type == "file" }.map { it.text }.distinct()
        val events = ArrayList<JSONObject>()
        for (name in names) {
            if (!seed && name in filesSent) continue
            val f = s.attachmentFile(name); if (!f.exists()) continue
            var ok = true
            for (t in targets) {
                val path = "$userId/$t/$name"
                if (upload(path, f)) events.add(event(t, "file", "put", name, null, path)) else ok = false
            }
            if (ok) filesSent.add(name)
        }
        for ((k, v) in changed) for (t in targets) events.add(event(t, k.substringBefore("|"), "put", k.substringAfter("|"), JSONObject(v), null))
        for (k in removed) for (t in targets) events.add(event(t, k.substringBefore("|"), "del", k.substringAfter("|"), null, null))
        events.chunked(40).forEach { chunk ->
            val (code, body) = call("POST", "/rest/v1/sync_events", JSONArray(chunk).toString().toByteArray(), mapOf("Prefer" to "return=minimal"))
            if (code !in 200..299) throw IllegalStateException(failure(code, body))
        }
        changed.forEach { (k, v) -> hashes[k] = sha(v) }
        removed.forEach { hashes.remove(it) }
        saveState()
        return changed.size + removed.size
    }

    private fun event(to: String, kind: String, op: String, id: String, payload: JSONObject?, path: String?): JSONObject =
        JSONObject().put("from_device", deviceId).put("to_device", to).put("kind", kind).put("op", op).put("entity_id", id)
            .put("payload", payload ?: JSONObject.NULL).put("file_path", path ?: JSONObject.NULL)
}
