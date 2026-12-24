// A small Markdown reader, the same rules as extension/src/markdown.js
package notesync.app.data

sealed interface Inline {
    data class Text(val text: String) : Inline
    data class Code(val text: String) : Inline
    data class Bold(val content: List<Inline>) : Inline
    data class Italic(val content: List<Inline>) : Inline
    data class Struck(val content: List<Inline>) : Inline
    // To another note, by its title
    data class NoteLink(val name: String) : Inline
    data class Link(val address: String, val content: List<Inline>) : Inline
}

sealed interface Block {
    data class Paragraph(val content: List<Inline>) : Block
    data class Heading(val level: Int, val content: List<Inline>) : Block
    data class Code(val text: String) : Block
    data class Quote(val content: List<Block>) : Block
    data object Rule : Block
    data class Items(val start: Int?, val items: List<Item>) : Block
}

// done: null = a plain list item, not a task. line: where a task is in the text.
data class Item(val content: List<Inline>, val done: Boolean? = null, val nested: List<Block.Items> = emptyList(), val line: Int? = null)

private class Pattern(regex: String, val make: (MatchResult) -> Inline) {
    val regex = Regex(regex)
}

private val INLINE = listOf(
    Pattern("""\\([\\`*_~\[\]()#+\-.!>])""") { Inline.Text(it.groupValues[1]) },
    Pattern("""`([^`]+)`""") { Inline.Code(it.groupValues[1]) },
    Pattern("""\[\[([^\[\]\n]+)\]\]""") { Inline.NoteLink(it.groupValues[1].trim()) },
    Pattern("""\[([^\]]+)\]\(([^()\s]+)\)""") { link(it.groupValues[2], it.groupValues[1], it.value) },
    Pattern("""https?://[^\s<>]*[^\s<>.,;:!?)\]'"]""") { Inline.Link(it.value, listOf(Inline.Text(it.value))) },
    Pattern("""\*\*([^\s*](?:.*?[^\s*])?)\*\*""") { Inline.Bold(readInline(it.groupValues[1])) },
    Pattern("""(?<![\w_])__([^\s_](?:.*?[^\s_])?)__(?![\w_])""") { Inline.Bold(readInline(it.groupValues[1])) },
    Pattern("""~~([^\s~](?:.*?[^\s~])?)~~""") { Inline.Struck(readInline(it.groupValues[1])) },
    Pattern("""\*([^\s*](?:[^*]*[^\s*])?)\*""") { Inline.Italic(readInline(it.groupValues[1])) },
    Pattern("""(?<![\w_])_([^\s_](?:[^_]*[^\s_])?)_(?![\w_])""") { Inline.Italic(readInline(it.groupValues[1])) },
)

private val SAFE_LINK = Regex("^(https?://|mailto:)", RegexOption.IGNORE_CASE)

private fun link(address: String, text: String, original: String) =
    if (SAFE_LINK.containsMatchIn(address)) Inline.Link(address, readInline(text)) else Inline.Text(original)

fun readInline(text: String): List<Inline> = buildList {
    var position = 0
    // The next match of each pattern, looked up again only when it was passed
    val next = arrayOfNulls<MatchResult>(INLINE.size)
    val finished = BooleanArray(INLINE.size)
    while (position < text.length) {
        for (i in INLINE.indices) {
            if (!finished[i] && (next[i] == null || next[i]!!.range.first < position)) {
                next[i] = INLINE[i].regex.find(text, position)
                finished[i] = next[i] == null
            }
        }
        val first = INLINE.indices.filter { !finished[it] }.minByOrNull { next[it]!!.range.first }
        if (first == null) {
            add(Inline.Text(text.substring(position)))
            break
        }
        val match = next[first]!!
        if (match.range.first > position) {
            add(Inline.Text(text.substring(position, match.range.first)))
        }
        add(INLINE[first].make(match))
        position = match.range.last + 1
    }
}

private val LIST_ITEM = Regex("""^(\s*)([-*+]|\d{1,9}[.)])\s+(.*)$""")
private val TASK = Regex("""^\[([ xX])\]\s+(.*)$""")
// By hand: a regex that repeats a group runs out of stack on a very long line
private fun isRule(line: String): Boolean {
    val marks = line.filterNot { it.isWhitespace() }
    return marks.length >= 3 && marks[0] in "-*_" && marks.all { it == marks[0] } && line.takeWhile { it == ' ' }.length <= 3
}
private val HEADING = Regex("""^(#{1,6})\s+(.*?)(?:\s+#+)?\s*$""")
private val FENCE = Regex("""^\s*```""")
private val QUOTE = Regex("""^\s*>""")
private val QUOTE_MARK = Regex("""^\s*> ?""")

private operator fun Regex.contains(line: String) = containsMatchIn(line)
private fun startsBlock(line: String) = line in FENCE || line in HEADING || isRule(line) || line in QUOTE || line in LIST_ITEM
private fun lineBreak() = Inline.Text("\n")

// first: the line of the whole text that lines[0] is on
private fun readList(lines: List<String>, start: Int, first: Int): Pair<Block.Items, Int> {
    val (indent, marker) = LIST_ITEM.find(lines[start])!!.destructured
    val ordered = marker[0].isDigit()
    val items = mutableListOf<Item>()
    var i = start
    while (i < lines.size) {
        val match = LIST_ITEM.find(lines[i]) ?: break
        val (itemIndent, itemMarker, itemText) = match.destructured
        if (itemIndent.length < indent.length || isRule(lines[i])) {
            break
        }
        if (itemIndent.length > indent.length + 1) {
            val (nested, next) = readList(lines, i, first)
            items[items.lastIndex] = items.last().let { it.copy(nested = it.nested + nested) }
            i = next
            continue
        }
        if (itemMarker[0].isDigit() != ordered) {
            break
        }
        val task = TASK.find(itemText)
        val content = readInline(task?.groupValues?.get(2) ?: itemText).toMutableList()
        val line = (first + i).takeIf { task != null }
        i++
        // Lines that belong to the row, written below it
        while (i < lines.size && lines[i].isNotBlank() && !startsBlock(lines[i]) && lines[i][0].isWhitespace()) {
            content += lineBreak()
            content += readInline(lines[i].trim())
            i++
        }
        items += Item(content, task?.let { it.groupValues[1] != " " }, line = line)
    }
    return Block.Items(if (ordered) marker.dropLast(1).toInt() else null, items) to i
}

private val TASK_LINE = Regex("""^((?:\s*>)*\s*(?:[-*+]|\d{1,9}[.)])\s+\[)[ xX](?=\]\s)""")

// The text with the task on this line ticked or not
fun setTask(text: String, line: Int, done: Boolean): String =
    text.lines().mapIndexed { i, it -> if (i == line) TASK_LINE.replace(it) { found -> found.groupValues[1] + if (done) "x" else " " } else it }.joinToString("\n")

fun parseMarkdown(text: String, first: Int = 0): List<Block> {
    val lines = text.lines()
    val blocks = mutableListOf<Block>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        val heading = HEADING.find(line)
        when {
            line.isBlank() -> i++
            line in FENCE -> {
                val code = lines.drop(i + 1).takeWhile { it !in FENCE }
                i += code.size + 2
                blocks += Block.Code(code.joinToString("\n"))
            }
            heading != null -> {
                blocks += Block.Heading(heading.groupValues[1].length, readInline(heading.groupValues[2]))
                i++
            }
            isRule(line) -> {
                blocks += Block.Rule
                i++
            }
            line in QUOTE -> {
                val quoted = lines.drop(i).takeWhile { it in QUOTE }
                blocks += Block.Quote(parseMarkdown(quoted.joinToString("\n") { it.replaceFirst(QUOTE_MARK, "") }, first + i))
                i += quoted.size
            }
            line in LIST_ITEM -> {
                val (list, next) = readList(lines, i, first)
                blocks += list
                i = next
            }
            else -> {
                // Notes are typed line by line, so a line break stays one
                val content = mutableListOf<Inline>()
                while (i < lines.size && lines[i].isNotBlank() && (content.isEmpty() || !startsBlock(lines[i]))) {
                    if (content.isNotEmpty()) {
                        content += lineBreak()
                    }
                    content += readInline(lines[i].trim())
                    i++
                }
                blocks += Block.Paragraph(content)
            }
        }
    }
    return blocks
}
