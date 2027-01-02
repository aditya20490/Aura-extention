@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.universalfiles.app.ui

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.universalfiles.app.AppViewModel
import com.universalfiles.app.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

private val SONG_KINDS = setOf(FileKind.AUDIO, FileKind.VIDEO)
private val TAB_NAMES = listOf("Words", "Sync", "Details", "Preview")

private fun realFile(p: String?): File? = p?.takeUnless { it.startsWith("content:") }?.let { File(it) }

private fun isTemporary(ctx: Context, f: File): Boolean {
    val temp = listOfNotNull(ctx.cacheDir, ctx.filesDir, ctx.getExternalFilesDir(null)?.let { File(it, "Opened") })
    return temp.any { f.absolutePath.startsWith(it.absolutePath + "/") }
}

private fun songNextTo(lrc: File): String? = lrc.parentFile?.listFiles()?.firstOrNull {
    it.isFile && it.nameWithoutExtension.equals(lrc.nameWithoutExtension, true) &&
        FileKinds.detect(it, sniff = false) in SONG_KINDS
}?.absolutePath

private fun displayName(ctx: Context, audio: String): String {
    if (!audio.startsWith("content:")) return File(audio).name
    return try {
        ctx.contentResolver.query(Uri.parse(audio), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "song"
    } catch (e: Exception) {
        "song"
    }
}

private fun readTags(ctx: Context, audio: String): LrcMeta {
    val r = MediaMetadataRetriever()
    return try {
        if (audio.startsWith("content:")) r.setDataSource(ctx, Uri.parse(audio)) else r.setDataSource(audio)
        LrcMeta(
            title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: "",
            artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: "",
            album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM) ?: ""
        )
    } catch (e: Exception) {
        LrcMeta()
    } finally {
        try {
            r.release()
        } catch (_: Exception) {
        }
    }
}

/** Reads a lyrics file (UTF-8 or UTF-16). Returns null if it is too big or not text. */
private fun readLyrics(input: InputStream): String? {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val n = input.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > MAX_EDIT_BYTES) return null
    }
    val b = out.toByteArray()
    val wide = b.size >= 2 && ((b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) ||
        (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()))
    val s = String(b, if (wide) Charsets.UTF_16 else Charsets.UTF_8)
    return if (s.contains('\u0000')) null else s
}

private fun cleanName(input: String): String {
    var n = input.trim().replace(Regex("""[\\/:*?"<>|]"""), "_")
    if (n.endsWith(".lrc", true)) n = n.dropLast(4)
    return n.ifBlank { "lyrics" } + ".lrc"
}

@Composable
fun LrcScreen(vm: AppViewModel, s: LrcSession) {
    val ctx = LocalContext.current
    val view = LocalView.current
    val haptic = LocalHapticFeedback.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val exo = remember { ExoPlayer.Builder(ctx).build() }

    var pos by remember { mutableLongStateOf(0L) }
    var duration by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(false) }
    var speed by remember { mutableFloatStateOf(1f) }
    var problem by remember { mutableStateOf<String?>(null) }
    var songName by remember { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var saveAs by remember { mutableStateOf<String?>(null) }
    var replaceName by remember { mutableStateOf<String?>(null) }
    var warnings by remember { mutableStateOf<List<String>?>(null) }
    var incoming by remember { mutableStateOf<String?>(null) }
    var leaving by remember { mutableStateOf(false) }
    var hasDraft by remember {
        mutableStateOf(s.sourcePath == null && LrcSession.draftFile(ctx.filesDir).exists())
    }

    fun setSong(new: String) {
        if (s.audio != null && s.audio != new) {
            s.meta = s.meta.copy(title = "", artist = "", album = "", length = "")
            s.dirty = true
        }
        s.audio = new
    }

    fun applyImport(raw: String) {
        if (Lrc.parse(raw).lines.any { it.time != null }) {
            val old = s.meta
            s.load(raw)
            s.meta = s.meta.copy(
                title = s.meta.title.ifBlank { old.title },
                artist = s.meta.artist.ifBlank { old.artist },
                album = s.meta.album.ifBlank { old.album },
                length = s.meta.length.ifBlank { old.length }
            )
            s.dirty = true
        } else {
            s.text = raw
            s.textEdited = true
            s.commitText()
        }
    }

    val songPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) setSong(uri.toString())
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val raw = withContext(Dispatchers.IO) {
                try {
                    ctx.contentResolver.openInputStream(uri)?.use { readLyrics(it) }
                } catch (e: Exception) {
                    null
                }
            }
            when {
                raw == null -> vm.toast("Couldn't read that file")
                s.lines.isEmpty() -> applyImport(raw)
                else -> incoming = raw
            }
        }
    }

    LaunchedEffect(s) {
        if (!s.loaded) {
            val src = s.sourcePath?.let { File(it) }
            if (src != null && src.isFile) {
                val raw = withContext(Dispatchers.IO) {
                    try {
                        src.inputStream().use { readLyrics(it) }
                    } catch (e: Exception) {
                        null
                    }
                }
                if (raw == null) vm.toast("Couldn't read that file")
                else {
                    s.load(raw)
                    if (s.audio == null) s.audio = withContext(Dispatchers.IO) { songNextTo(src) }
                    if (s.lines.isNotEmpty()) s.tab = if (s.lines.all { it.time != null }) 3 else 1
                }
            }
            s.loaded = true
        }
    }

    LaunchedEffect(s.audio) {
        val a = s.audio ?: return@LaunchedEffect
        problem = null
        duration = 0L
        pos = 0L
        exo.setMediaItem(MediaItem.fromUri(if (a.startsWith("content:")) Uri.parse(a) else Uri.fromFile(File(a))))
        exo.prepare()
        val (name, tags) = withContext(Dispatchers.IO) { displayName(ctx, a) to readTags(ctx, a) }
        songName = name
        val m = s.meta
        s.meta = m.copy(
            title = m.title.ifBlank { tags.title.ifBlank { name.substringBeforeLast('.') } },
            artist = m.artist.ifBlank { tags.artist },
            album = m.album.ifBlank { tags.album }
        )
    }

    LaunchedEffect(Unit) {
        while (true) {
            pos = exo.currentPosition
            playing = exo.isPlaying
            val d = exo.duration
            if (d > 0) {
                duration = d
                val len = Lrc.clock(d)
                if (s.meta.length != len) s.meta = s.meta.copy(length = len)
            }
            delay(50)
        }
    }

    DisposableEffect(exo) {
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                problem = "Can't play this song. Choose it again or pick another."
            }
        }
        exo.addListener(listener)
        val life = (ctx as? ComponentActivity)?.lifecycle
        val pauseOnLeave = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) exo.pause() }
        life?.addObserver(pauseOnLeave)
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            life?.removeObserver(pauseOnLeave)
            exo.removeListener(listener)
            exo.release()
        }
    }

    fun seek(ms: Long) {
        exo.seekTo(ms.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE))
        pos = exo.currentPosition
    }

    fun playFrom(ms: Long) {
        seek(ms)
        exo.play()
    }

    fun toggle() {
        if (exo.isPlaying) exo.pause()
        else {
            if (exo.playbackState == Player.STATE_ENDED) exo.seekTo(0)
            exo.play()
        }
    }

    /** Song time for a tap, corrected for the finger being a little late. */
    fun tapTime(): Long =
        exo.currentPosition - if (exo.isPlaying) (s.tapDelay * speed).toLong() else 0L

    fun chooseSong() {
        if (vm.hasAccess) picking = true else songPicker.launch(arrayOf("audio/*", "video/*"))
    }

    fun songFile(): File? = realFile(s.audio)?.takeUnless { isTemporary(ctx, it) }

    fun sourceFile(): File? = realFile(s.sourcePath)?.takeUnless { isTemporary(ctx, it) }

    fun targetFolder(): File? = (songFile() ?: sourceFile())?.parentFile?.takeIf { it.canWrite() }

    fun defaultName(): String {
        val base = songFile()?.nameWithoutExtension
            ?: songName.substringBeforeLast('.').ifBlank { null }
            ?: realFile(s.sourcePath)?.nameWithoutExtension
            ?: s.meta.title
        return cleanName(base)
    }

    fun write(name: String) {
        val folder = targetFolder()
        val data = s.output().toByteArray(Charsets.UTF_8)
        val previous = s.savedPath?.takeIf { s.savedName == name }
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    if (folder != null) {
                        val f = File(folder, name)
                        FileOps.writeAtomic(f, data)
                        MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null)
                        f.absolutePath
                    } else Downloads.save(ctx, name, previous) { it.write(data) }
                } catch (e: Exception) {
                    null
                }
            }
            if (result == null) vm.toast("Save failed")
            else {
                s.savedPath = result
                s.savedName = name
                s.dirty = false
                LrcSession.draftFile(ctx.filesDir).delete()
                hasDraft = false
                vm.tabs.removeAll { it.path == result && !it.dirty }
                vm.refreshTick++
                vm.toast("Saved $name to " + (folder?.name ?: "Download"))
            }
        }
    }

    fun startSave() {
        s.commitText()
        val found = Lrc.problems(s.lines, duration)
        when {
            s.lines.isEmpty() -> vm.toast("Add some lyrics first")
            found.isNotEmpty() -> warnings = found
            else -> saveAs = defaultName()
        }
    }

    fun share() {
        s.commitText()
        if (s.lines.isEmpty()) {
            vm.toast("Add some lyrics first")
            return
        }
        try {
            val f = File(File(ctx.cacheDir, "lrc"), defaultName())
            f.parentFile?.mkdirs()
            f.writeText(s.output())
            FileActions.share(ctx, listOf(f))
        } catch (e: Exception) {
            vm.toast("Couldn't share")
        }
    }

    fun openAsText() {
        val f = (s.savedPath?.takeIf { it.startsWith("/") } ?: s.sourcePath)?.let { File(it) }
        if (s.dirty || s.textEdited || f == null || !f.isFile) vm.toast("Save it first")
        else vm.openLrcAsText(f)
    }

    fun leave() {
        if (s.dirty || s.textEdited) leaving = true else vm.closeLrc()
    }

    BackHandler { leave() }

    ViewerScaffold(
        title = "Lyrics maker",
        subtitle = if (s.audio == null) "No song chosen" else songName,
        snackbar = vm.snackbar,
        onBack = { leave() },
        actions = {
            IconButton(onClick = { startSave() }) { Icon(Icons.Filled.Save, "Save") }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Choose song") }, onClick = { menu = false; chooseSong() })
                    DropdownMenuItem(text = { Text("Import lyrics file") }, onClick = { menu = false; importer.launch(arrayOf("*/*")) })
                    DropdownMenuItem(text = { Text("Share") }, onClick = { menu = false; share() })
                    DropdownMenuItem(text = { Text("Open as text") }, onClick = { menu = false; openAsText() })
                }
            }
        },
        bottomBar = {
            if (s.audio != null && (s.tab == 1 || s.tab == 3)) {
                PlayerBar(
                    pos = pos,
                    duration = duration,
                    playing = playing,
                    speed = speed,
                    onSeek = { seek(it) },
                    onToggle = { toggle() },
                    onSpeed = {
                        speed = when (speed) {
                            1f -> 0.75f
                            0.75f -> 0.5f
                            else -> 1f
                        }
                        exo.setPlaybackSpeed(speed)
                    }
                )
            }
        }
    ) { pad ->
        Column(Modifier.padding(pad).fillMaxSize()) {
            TabRow(selectedTabIndex = s.tab) {
                TAB_NAMES.forEachIndexed { i, name ->
                    Tab(
                        selected = s.tab == i,
                        onClick = { s.commitText(); s.tab = i },
                        text = { Text(name, maxLines = 1) }
                    )
                }
            }
            problem?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(12.dp))
            }
            when (s.tab) {
                0 -> Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { chooseSong() }, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Filled.Audiotrack, null)
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (s.audio == null) "Choose song" else songName,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (hasDraft && s.lines.isEmpty() && s.text.isBlank()) {
                        TextButton(onClick = {
                            try {
                                s.load(LrcSession.draftFile(ctx.filesDir).readText())
                                s.dirty = true
                                s.tab = 1
                            } catch (e: Exception) {
                                vm.toast("Couldn't open the draft")
                            }
                            hasDraft = false
                        }) { Text("Continue last draft") }
                    }
                    OutlinedTextField(
                        value = s.text,
                        onValueChange = { s.text = it; s.textEdited = true },
                        placeholder = { Text("Type or paste the lyrics, one line each") },
                        modifier = Modifier.fillMaxWidth().weight(1f)
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val clip = clipboard.getText()?.text
                            if (clip.isNullOrBlank()) vm.toast("Nothing to paste")
                            else {
                                s.text = if (s.text.isBlank()) clip else s.text.trimEnd() + "\n" + clip
                                s.textEdited = true
                            }
                        }) { Text("Paste") }
                        OutlinedButton(onClick = { importer.launch(arrayOf("*/*")) }) { Text("Import") }
                        FilterChip(
                            selected = s.dropLabels,
                            onClick = { s.dropLabels = !s.dropLabels },
                            label = { Text("Skip [Chorus] labels") }
                        )
                    }
                    Button(
                        onClick = { s.commitText(); s.tab = 1 },
                        enabled = s.text.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()
                    ) { Text("Start syncing") }
                }
                1 -> SyncTab(
                    s = s,
                    playing = playing,
                    onMain = {
                        if (!exo.isPlaying) toggle()
                        else {
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            s.tap(tapTime())
                        }
                    },
                    onBreak = { s.addBreak(tapTime()) },
                    onSeek = { seek(it) },
                    onPlayFrom = { playFrom(it) }
                )
                2 -> DetailsTab(s)
                else -> PreviewTab(s, pos) { playFrom(it) }
            }
        }
    }

    if (picking) {
        val start = songFile()?.parentFile ?: sourceFile()?.parentFile
            ?: Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
                .takeIf { it.isDirectory }
            ?: Storage.primaryRoot
        SongPicker(
            start = start,
            onDismiss = { picking = false },
            onOther = { picking = false; songPicker.launch(arrayOf("audio/*", "video/*")) },
            onPick = { picking = false; setSong(it.absolutePath) }
        )
    }

    warnings?.let { list ->
        ConfirmDialog(
            title = "Check before saving",
            text = list.joinToString("\n"),
            confirm = "Save anyway",
            onDismiss = { warnings = null },
            onConfirm = { warnings = null; saveAs = defaultName() }
        )
    }

    saveAs?.let { initial ->
        TextInputDialog(
            title = "Save lyrics",
            label = "File name",
            initial = initial,
            confirm = "Save",
            selectBaseName = true,
            hint = "Saves in " + (targetFolder()?.name ?: "Download"),
            onDismiss = { saveAs = null },
            onConfirm = { input ->
                saveAs = null
                val name = cleanName(input)
                val existing = targetFolder()?.let { File(it, name) }
                if (existing != null && existing.exists() && existing.absolutePath != s.savedPath) replaceName = name
                else write(name)
            }
        )
    }

    replaceName?.let { name ->
        ConfirmDialog(
            title = "Replace file?",
            text = "$name is already there.",
            confirm = "Replace",
            onDismiss = { replaceName = null },
            onConfirm = { replaceName = null; write(name) }
        )
    }

    incoming?.let { raw ->
        ConfirmDialog(
            title = "Replace lyrics?",
            text = "The imported file will replace what you have now.",
            confirm = "Replace",
            onDismiss = { incoming = null },
            onConfirm = { incoming = null; applyImport(raw) }
        )
    }

    if (leaving) {
        AlertDialog(
            onDismissRequest = { leaving = false },
            title = { Text("Not saved yet") },
            text = { Text("Keep a draft to finish later?") },
            confirmButton = {
                TextButton(onClick = {
                    leaving = false
                    s.writeDraft(ctx.filesDir)
                    vm.closeLrc()
                }) { Text("Keep draft") }
            },
            dismissButton = {
                TextButton(onClick = { leaving = false; vm.closeLrc() }) { Text("Discard") }
            }
        )
    }
}

@Composable
private fun PlayerBar(
    pos: Long,
    duration: Long,
    playing: Boolean,
    speed: Float,
    onSeek: (Long) -> Unit,
    onToggle: () -> Unit,
    onSpeed: () -> Unit
) {
    Surface(tonalElevation = 3.dp) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
            val max = duration.toFloat().coerceAtLeast(1f)
            Slider(
                value = pos.toFloat().coerceIn(0f, max),
                onValueChange = { onSeek(it.toLong()) },
                valueRange = 0f..max
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${Lrc.clock(pos)} / ${Lrc.clock(duration)}", style = MaterialTheme.typography.labelMedium)
                Spacer(Modifier.weight(1f))
                IconButton(onClick = { onSeek(pos - 3000) }) { Icon(Icons.Filled.FastRewind, "Back 3 seconds") }
                FilledIconButton(onClick = onToggle) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow, "Play or pause")
                }
                IconButton(onClick = { onSeek(pos + 3000) }) { Icon(Icons.Filled.FastForward, "Forward 3 seconds") }
                TextButton(onClick = onSpeed) { Text(if (speed == 1f) "1x" else "${speed}x") }
            }
        }
    }
}

@Composable
private fun SyncTab(
    s: LrcSession,
    playing: Boolean,
    onMain: () -> Unit,
    onBreak: () -> Unit,
    onSeek: (Long) -> Unit,
    onPlayFrom: (Long) -> Unit
) {
    val list = rememberLazyListState()
    LaunchedEffect(s.cursor) {
        if (s.lines.isNotEmpty()) list.animateScrollToItem((s.cursor - 2).coerceIn(0, s.lines.lastIndex))
    }
    Column(Modifier.fillMaxSize()) {
        FlowRow(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = s.wordMode,
                onClick = { s.wordMode = !s.wordMode; s.wordCursor = 0 },
                label = { Text("Word by word") }
            )
            AssistChip(
                onClick = { s.tapDelay = (s.tapDelay + 100) % 400 },
                label = { Text("Late tap fix: 0.${s.tapDelay / 100}s") }
            )
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
            itemsIndexed(s.lines) { i, line ->
                val current = i == s.cursor
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(if (current) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                        .clickable {
                            s.select(i)
                            line.time?.let { onSeek(it - 2000) }
                        }
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    Row {
                        Text(
                            line.time?.let { Lrc.stamp(it) } ?: "--:--.--",
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.width(96.dp)
                        )
                        Text(line.text.ifEmpty { "♪" })
                    }
                    if (current) {
                        Row(Modifier.horizontalScroll(rememberScrollState())) {
                            val t = line.time
                            if (t != null) {
                                TextButton(onClick = { s.nudge(i, -100) }) { Text("−0.1s") }
                                TextButton(onClick = { s.nudge(i, 100) }) { Text("+0.1s") }
                                TextButton(onClick = { onPlayFrom(t) }) { Text("Hear") }
                                TextButton(onClick = { s.clearTime(i) }) { Text("Clear") }
                            }
                            TextButton(onClick = { s.delete(i) }) { Text("Delete") }
                        }
                    }
                }
            }
        }
        Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { s.undo() }, enabled = s.canUndo, modifier = Modifier.weight(1f)) {
                Text("Undo")
            }
            OutlinedButton(onClick = onBreak, enabled = s.audio != null, modifier = Modifier.weight(1f)) {
                Text("♪ Music break")
            }
        }
        val next = s.lines.getOrNull(s.cursor)
        val label = when {
            s.audio == null -> "Choose a song first"
            s.lines.isEmpty() -> "Add words first"
            next == null -> "All done ✓"
            !playing -> "▶ Play"
            s.wordMode && next.text.isNotEmpty() -> {
                val words = if (next.words.isEmpty()) next.text.split(Regex("\\s+")) else next.words.map { it.text.trim() }
                "TAP: " + (words.getOrNull(s.wordCursor) ?: "")
            }
            else -> "TAP"
        }
        Button(
            onClick = onMain,
            enabled = s.audio != null && next != null,
            modifier = Modifier.fillMaxWidth().padding(12.dp).height(72.dp)
        ) { Text(label, style = MaterialTheme.typography.titleLarge, maxLines = 1) }
    }
}

@Composable
private fun DetailsTab(s: LrcSession) {
    var offset by remember { mutableStateOf(if (s.meta.offset == 0) "" else s.meta.offset.toString()) }

    @Composable
    fun Field(label: String, value: String, change: (String) -> Unit) {
        OutlinedTextField(
            value = value,
            onValueChange = { change(it); s.dirty = true },
            label = { Text(label) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Field("Song title", s.meta.title) { s.meta = s.meta.copy(title = it) }
        Field("Artist", s.meta.artist) { s.meta = s.meta.copy(artist = it) }
        Field("Album", s.meta.album) { s.meta = s.meta.copy(album = it) }
        Field("Lyrics by", s.meta.author) { s.meta = s.meta.copy(author = it) }
        Field("Synced by", s.meta.creator) { s.meta = s.meta.copy(creator = it) }
        Text("Length: " + s.meta.length.ifEmpty { "—" })
        Field("Offset (milliseconds, + = earlier)", offset) { input ->
            offset = input.filter { it.isDigit() || it == '-' }.take(7)
            s.meta = s.meta.copy(offset = offset.toIntOrNull() ?: 0)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Join repeated lines", Modifier.weight(1f))
            Switch(checked = s.joinRepeats, onCheckedChange = { s.joinRepeats = it; s.dirty = true })
        }
        Text("Move all lines", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("−0.5s" to -500L, "−0.1s" to -100L, "+0.1s" to 100L, "+0.5s" to 500L).forEach { (label, by) ->
                OutlinedButton(onClick = { s.shiftAll(by) }) { Text(label) }
            }
        }
        TextButton(onClick = { s.clearAll() }) { Text("Clear all times") }
    }
}

@Composable
private fun PreviewTab(s: LrcSession, pos: Long, onPlayFrom: (Long) -> Unit) {
    val shown = s.lines.filter { it.time != null }.sortedBy { it.time }
    val now = pos + s.meta.offset
    val active = shown.indexOfLast { (it.time ?: 0L) <= now }
    val list = rememberLazyListState()
    LaunchedEffect(active) {
        if (active >= 0 && active < shown.size) list.animateScrollToItem(active)
    }
    val next = shown.getOrNull(active + 1)
    val quiet = active < 0 || shown[active].text.isEmpty()
    val left = (next?.time ?: 0L) - now
    // Count-down dots just before singing starts again.
    val dots = if (quiet && next != null && left in 1L..3000L) "● ".repeat(((left + 999) / 1000).toInt()) else ""

    Column(Modifier.fillMaxSize()) {
        Text(
            dots,
            textAlign = TextAlign.Center,
            color = MaterialTheme.colorScheme.primary,
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.fillMaxWidth().padding(8.dp)
        )
        LazyColumn(
            Modifier.fillMaxWidth().weight(1f),
            state = list,
            contentPadding = PaddingValues(top = 120.dp, bottom = 240.dp, start = 16.dp, end = 16.dp)
        ) {
            itemsIndexed(shown) { i, line ->
                val on = i == active
                val bright = MaterialTheme.colorScheme.primary
                val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.35f)
                val words = if (on && line.wordTimed) {
                    buildAnnotatedString {
                        line.words.forEach { w ->
                            withStyle(SpanStyle(color = if ((w.time ?: 0L) <= now) bright else dim)) { append(w.text) }
                        }
                    }
                } else AnnotatedString(line.text.ifEmpty { "♪" })
                Text(
                    words,
                    textAlign = TextAlign.Center,
                    style = if (on) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.bodyLarge,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Normal,
                    color = if (on) bright else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { onPlayFrom((line.time ?: 0L) - s.meta.offset) }
                        .padding(vertical = 10.dp)
                )
            }
        }
    }
}

@Composable
private fun SongPicker(start: File, onDismiss: () -> Unit, onOther: () -> Unit, onPick: (File) -> Unit) {
    var dir by remember { mutableStateOf(start) }
    var files by remember { mutableStateOf<List<File>>(emptyList()) }
    LaunchedEffect(dir) {
        files = withContext(Dispatchers.IO) {
            dir.listFiles().orEmpty()
                .filter { !it.name.startsWith(".") && (it.isDirectory || FileKinds.detect(it, sniff = false) in SONG_KINDS) }
                .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(dir.name.ifEmpty { "Phone" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(Modifier.heightIn(max = 420.dp)) {
                val parent = dir.parentFile
                if (parent != null && dir != Storage.primaryRoot) {
                    item {
                        ListItem(
                            modifier = Modifier.clickable { dir = parent },
                            leadingContent = { Icon(Icons.Filled.ArrowUpward, null) },
                            headlineContent = { Text("Back") }
                        )
                    }
                }
                items(files) { f ->
                    ListItem(
                        modifier = Modifier.clickable { if (f.isDirectory) dir = f else onPick(f) },
                        leadingContent = { FileIcon(FileKinds.detect(f, sniff = false)) },
                        headlineContent = { Text(f.name, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onOther) { Text("Other apps") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
