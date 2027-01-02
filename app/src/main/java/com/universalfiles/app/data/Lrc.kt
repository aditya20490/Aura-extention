package com.universalfiles.app.data

/** One timed piece of a line. [text] keeps its trailing space so syllables join back correctly. */
data class LrcWord(val text: String, val time: Long? = null)

data class LrcLine(
    val text: String,
    val time: Long? = null,
    val words: List<LrcWord> = emptyList(),
    val end: Long? = null
) {
    val wordTimed: Boolean get() = time != null && words.isNotEmpty() && words.all { it.time != null }

    fun shifted(by: Long): LrcLine = copy(
        time = time?.let { maxOf(0L, it + by) },
        words = words.map { w -> w.copy(time = w.time?.let { maxOf(0L, it + by) }) },
        end = end?.let { maxOf(0L, it + by) }
    )
}

data class LrcMeta(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val author: String = "",
    val creator: String = "",
    val length: String = "",
    val offset: Int = 0
)

data class LrcDoc(val meta: LrcMeta, val lines: List<LrcLine>, val extra: List<String>, val crlf: Boolean)

object Lrc {
    private val timeRe = Regex("""(\d{1,3}):([0-5]?\d)(?:[.:](\d{1,3}))?""")
    private val stampRe = Regex("""^\s*\[(\d{1,3}:[0-5]?\d(?:[.:]\d{1,3})?)]""")
    private val wordRe = Regex("""<(\d{1,3}:[0-5]?\d(?:[.:]\d{1,3})?)>""")
    private val tagRe = Regex("""^\s*\[(ti|ar|al|au|lr|by|offset|length|re|tool|ve|#)\s*:(.*)]\s*$""", RegexOption.IGNORE_CASE)
    private val labelRe = Regex("""^[\[(]\s*(intro|verse|chorus|hook|bridge|outro|pre-?chorus|refrain|interlude|instrumental)\b[^\])]*[\])]$""", RegexOption.IGNORE_CASE)

    fun parseTime(s: String): Long? {
        val m = timeRe.matchEntire(s.trim()) ?: return null
        val (mm, ss, frac) = m.destructured
        val ms = if (frac.isEmpty()) 0L else frac.padEnd(3, '0').toLong()
        return mm.toLong() * 60_000 + ss.toLong() * 1000 + ms
    }

    private fun two(v: Long) = v.toString().padStart(2, '0')

    /** mm:ss.xx, built by hand so the phone's language can't change the digits. */
    fun stamp(ms: Long): String {
        val cs = (maxOf(0L, ms) + 5) / 10
        return two(cs / 6000) + ":" + two(cs / 100 % 60) + "." + two(cs % 100)
    }

    fun clock(ms: Long): String {
        val s = maxOf(0L, ms) / 1000
        return two(s / 60) + ":" + two(s % 60)
    }

    fun parse(raw: String): LrcDoc {
        var meta = LrcMeta()
        val lines = ArrayList<LrcLine>()
        val extra = ArrayList<String>()
        val crlf = raw.contains("\r\n")
        for (source in raw.removePrefix("\uFEFF").lines()) {
            var rest = source
            val times = ArrayList<Long>()
            while (true) {
                val m = stampRe.find(rest) ?: break
                times.add(parseTime(m.groupValues[1]) ?: break)
                rest = rest.substring(m.range.last + 1)
            }
            if (times.isEmpty()) {
                val tag = tagRe.find(source)
                if (tag != null) {
                    val key = tag.groupValues[1].lowercase()
                    val v = tag.groupValues[2].trim()
                    when (key) {
                        "ti" -> meta = meta.copy(title = v)
                        "ar" -> meta = meta.copy(artist = v)
                        "al" -> meta = meta.copy(album = v)
                        "au", "lr" -> meta = meta.copy(author = v)
                        "by" -> meta = meta.copy(creator = v)
                        "length" -> meta = meta.copy(length = v)
                        "offset" -> meta = meta.copy(offset = v.removePrefix("+").toIntOrNull() ?: 0)
                        "#" -> extra.add("#:$v")
                        else -> Unit
                    }
                } else if (source.isNotBlank()) {
                    lines.add(LrcLine(source.trim()))
                }
                continue
            }
            val marks = wordRe.findAll(rest).toList()
            var text = rest.trim()
            val words = ArrayList<LrcWord>()
            var end: Long? = null
            if (marks.isNotEmpty()) {
                val lead = rest.substring(0, marks[0].range.first)
                if (lead.isNotBlank()) words.add(LrcWord(lead, times[0]))
                marks.forEachIndexed { i, m ->
                    val to = if (i < marks.lastIndex) marks[i + 1].range.first else rest.length
                    val piece = rest.substring(m.range.last + 1, to)
                    val t = parseTime(m.groupValues[1])
                    if (piece.isNotBlank()) words.add(LrcWord(piece, t))
                    else if (i == marks.lastIndex) end = t
                }
                text = words.joinToString("") { it.text }.trim()
            }
            val base = LrcLine(text, times[0], words, end)
            for (t in times) lines.add(base.shifted(t - times[0]))
        }
        val sorted = if (lines.all { it.time != null }) lines.sortedBy { it.time } else lines
        return LrcDoc(meta, sorted, extra, crlf)
    }

    /** Plain lyrics to lines. Keeps timings already made, so fixing a typo loses nothing. */
    fun retext(old: List<LrcLine>, text: String, dropLabels: Boolean): List<LrcLine> {
        val texts = text.lines().map { it.trim() }
            .filter { it.isNotEmpty() && !(dropLabels && labelRe.matches(it)) }
        val sung = old.filter { it.text.isNotEmpty() }
        if (texts.size == sung.size) {
            var i = 0
            return old.map { line ->
                if (line.text.isEmpty()) line
                else {
                    val t = texts[i++]
                    if (t == line.text) line else line.copy(text = t, words = emptyList(), end = null)
                }
            }
        }
        var from = 0
        return texts.map { t ->
            var found = -1
            for (i in from until sung.size) if (sung[i].text == t) { found = i; break }
            if (found >= 0) {
                from = found + 1
                sung[found]
            } else LrcLine(t)
        }
    }

    private fun clean(s: String) = s.replace('\n', ' ').replace('\r', ' ').trim()

    fun build(meta: LrcMeta, lines: List<LrcLine>, extra: List<String>, joinRepeats: Boolean, crlf: Boolean): String {
        val out = ArrayList<String>()
        fun tag(k: String, v: String) {
            if (clean(v).isNotEmpty()) out.add("[$k:${clean(v)}]")
        }
        tag("ti", meta.title)
        tag("ar", meta.artist)
        tag("al", meta.album)
        tag("au", meta.author)
        tag("by", meta.creator)
        tag("length", meta.length)
        if (meta.offset != 0) tag("offset", (if (meta.offset > 0) "+" else "") + meta.offset)
        tag("re", "Universal Files")
        extra.forEach { out.add("[$it]") }

        val ordered = if (lines.all { it.time != null }) lines.sortedBy { it.time } else lines
        val done = HashSet<String>()
        for (line in ordered) {
            val t = line.time
            val text = clean(line.text)
            if (t == null) {
                if (text.isNotEmpty()) out.add(text)
            } else if (line.wordTimed) {
                val body = line.words.joinToString("") { "<${stamp(it.time!!)}>${it.text}" }
                val tail = line.end?.let { "<${stamp(it)}>" } ?: ""
                out.add("[${stamp(t)}]$body$tail")
            } else if (joinRepeats && text.isNotEmpty()) {
                if (done.add(text)) {
                    val all = ordered.filter { it.time != null && !it.wordTimed && clean(it.text) == text }
                    out.add(all.joinToString("") { "[${stamp(it.time!!)}]" } + text)
                }
            } else {
                out.add("[${stamp(t)}]$text")
            }
        }
        val nl = if (crlf) "\r\n" else "\n"
        return out.joinToString(nl) + nl
    }

    /** Things worth telling the user before the file is saved. */
    fun problems(lines: List<LrcLine>, duration: Long): List<String> {
        val out = ArrayList<String>()
        if (lines.isEmpty()) out.add("There are no lyrics yet.")
        val untimed = lines.count { it.time == null }
        if (untimed > 0) out.add("$untimed line(s) have no time.")
        var prev = -1L
        var back = 0
        for (t in lines.mapNotNull { it.time }) {
            if (t < prev) back++
            prev = t
        }
        if (back > 0) out.add("$back line(s) start before the line above them.")
        val late = lines.count { duration > 0 && (it.time ?: 0L) > duration }
        if (late > 0) out.add("$late line(s) are timed after the song ends.")
        return out
    }
}
