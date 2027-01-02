package com.universalfiles.app.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

private class Snap(val lines: List<LrcLine>, val cursor: Int, val word: Int)

/** Everything being worked on in the lyrics maker. Lives in the view model. */
class LrcSession(val sourcePath: String?) {
    val lines = mutableStateListOf<LrcLine>()
    var meta by mutableStateOf(LrcMeta())
    var audio by mutableStateOf<String?>(null)
    var cursor by mutableIntStateOf(0)
    var wordCursor by mutableIntStateOf(0)
    var wordMode by mutableStateOf(false)
    var tapDelay by mutableIntStateOf(100)
    var joinRepeats by mutableStateOf(false)
    var dropLabels by mutableStateOf(true)
    var dirty by mutableStateOf(false)
    var canUndo by mutableStateOf(false)
    var tab by mutableIntStateOf(0)
    var text by mutableStateOf("")
    var textEdited by mutableStateOf(false)
    var loaded = false
    var savedPath: String? = null
    var savedName: String? = null
    var crlf = false
    private var extra: List<String> = emptyList()
    private val history = ArrayList<Snap>()

    private fun remember() {
        history.add(Snap(lines.toList(), cursor, wordCursor))
        if (history.size > 200) history.removeAt(0)
        canUndo = true
        dirty = true
    }

    private fun refreshText() {
        text = lines.filter { it.text.isNotEmpty() }.joinToString("\n") { it.text }
        textEdited = false
    }

    private fun replace(new: List<LrcLine>) {
        lines.clear()
        lines.addAll(new)
    }

    fun load(raw: String) {
        val doc = Lrc.parse(raw)
        meta = doc.meta
        crlf = doc.crlf
        replace(doc.lines)
        extra = doc.extra.filterNot { it.startsWith("#:audio=") || it.startsWith("#:source=") }
        doc.extra.firstOrNull { it.startsWith("#:audio=") }?.let { audio = it.removePrefix("#:audio=") }
        wordMode = lines.any { it.words.isNotEmpty() }
        cursor = lines.indexOfFirst { it.time == null }.let { if (it < 0) 0 else it }
        wordCursor = 0
        history.clear()
        canUndo = false
        refreshText()
    }

    fun commitText() {
        if (!textEdited) return
        remember()
        replace(Lrc.retext(lines.toList(), text, dropLabels))
        cursor = lines.indexOfFirst { it.time == null }.let { if (it < 0) 0 else it }
        wordCursor = 0
        refreshText()
    }

    fun select(i: Int) {
        cursor = i
        wordCursor = 0
    }

    /** Stamps the next line, or the next word in word-by-word mode. */
    fun tap(now: Long) {
        if (cursor !in lines.indices) return
        remember()
        val line = lines[cursor]
        val t = maxOf(0L, now)
        if (!wordMode || line.text.isEmpty()) {
            lines[cursor] = line.copy(time = t, words = emptyList(), end = null)
            cursor++
            return
        }
        var words = line.words
        if (words.isEmpty()) {
            val parts = line.text.split(Regex("\\s+")).filter { it.isNotEmpty() }
            words = parts.mapIndexed { i, p -> LrcWord(if (i < parts.lastIndex) "$p " else p) }
        }
        if (wordCursor == 0) words = words.map { it.copy(time = null) }
        val i = wordCursor.coerceIn(0, words.lastIndex)
        val updated = words.toMutableList()
        updated[i] = updated[i].copy(time = t)
        lines[cursor] = line.copy(time = if (i == 0) t else line.time, words = updated, end = null)
        if (i == updated.lastIndex) {
            cursor++
            wordCursor = 0
        } else wordCursor = i + 1
    }

    /** An empty timed line: clears the screen during music. */
    fun addBreak(now: Long) {
        remember()
        if (wordCursor > 0) {
            cursor++
            wordCursor = 0
        }
        val at = cursor.coerceIn(0, lines.size)
        if (at > 0 && lines[at - 1].words.isNotEmpty()) lines[at - 1] = lines[at - 1].copy(end = maxOf(0L, now))
        lines.add(at, LrcLine("", maxOf(0L, now)))
        cursor = at + 1
    }

    fun undo() {
        val s = history.removeLastOrNull() ?: return
        replace(s.lines)
        cursor = s.cursor
        wordCursor = s.word
        canUndo = history.isNotEmpty()
        dirty = true
        refreshText()
    }

    fun nudge(i: Int, by: Long) {
        if (i !in lines.indices || lines[i].time == null) return
        remember()
        lines[i] = lines[i].shifted(by)
    }

    fun shiftAll(by: Long) {
        remember()
        replace(lines.map { it.shifted(by) })
    }

    fun clearTime(i: Int) {
        if (i !in lines.indices) return
        remember()
        lines[i] = lines[i].copy(time = null, words = emptyList(), end = null)
        select(i)
    }

    fun clearAll() {
        remember()
        replace(lines.filter { it.text.isNotEmpty() }.map { LrcLine(it.text) })
        select(0)
    }

    fun delete(i: Int) {
        if (i !in lines.indices) return
        remember()
        lines.removeAt(i)
        select(i.coerceAtMost(lines.size))
        refreshText()
    }

    fun output(): String = Lrc.build(meta, lines.toList(), extra, joinRepeats, crlf)

    fun writeDraft(dir: File) {
        commitText()
        if (lines.isEmpty()) return
        val marks = extra + listOfNotNull(audio?.let { "#:audio=$it" })
        try {
            draftFile(dir).writeText(Lrc.build(meta, lines.toList(), marks, false, false))
        } catch (_: Exception) {
        }
    }

    companion object {
        fun draftFile(dir: File) = File(dir, "lrc_draft.lrc")
    }
}
