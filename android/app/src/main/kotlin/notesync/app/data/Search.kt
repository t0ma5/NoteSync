// Searching. Capitals and accents make no difference: "aakkoset" finds "Ääkköset". The same rules as in
// extension/shared/records.js.
package notesync.app.data

import java.text.Normalizer
import java.util.Locale

private const val MAX_LINES = 3
private const val MAX_CHARS = 200
private val ACCENTS = Regex("""\p{M}+""")
private val OTHER_LETTERS = Regex("[ıøłđæœßς]")
private val LETTERS = mapOf("ı" to "i", "ø" to "o", "ł" to "l", "đ" to "d", "æ" to "ae", "œ" to "oe", "ß" to "ss", "ς" to "σ")
private val SPACE = Regex("""[\s\p{Z}]+""")
// Not the # of a tag
private val LINE_START = Regex("""^\s*(?:[#>\-*+]+\s+)*(?:\[[ xX]\]\s+)?""")

private fun fold(text: String) = Normalizer.normalize(text, Normalizer.Form.NFD).replace(ACCENTS, "").lowercase(Locale.ROOT)
    .replace(OTHER_LETTERS) { LETTERS.getValue(it.value) }

// The words of what is typed into a search. All of them have to be somewhere in a note, in any order.
fun searchWords(text: String): List<String> = fold(text).split(SPACE).filter { it.isNotEmpty() }.distinct()

fun hasWords(texts: List<String>, words: List<String>): Boolean {
    if (words.isEmpty()) {
        return true
    }
    val all = fold(texts.joinToString("\n"))
    return words.all { it in all }
}

// Where the words are in a text: start and end of each place, in order and never overlapping
fun marksIn(text: String, words: List<String>): List<Pair<Int, Int>> {
    if (words.isEmpty()) {
        return emptyList()
    }
    val folded = StringBuilder()
    // For each letter of `folded` the part of the text it stands for
    val starts = mutableListOf<Int>()
    val ends = mutableListOf<Int>()
    var at = 0
    while (at < text.length) {
        val end = at + Character.charCount(text.codePointAt(at))
        val simple = fold(text.substring(at, end))
        if (simple.isEmpty() && ends.isNotEmpty()) {
            // An accent that is written after its letter
            val start = starts.last()
            for (i in ends.indices.reversed().takeWhile { starts[it] == start }) {
                ends[i] = end
            }
        }
        repeat(simple.length) {
            starts += at
            ends += end
        }
        folded.append(simple)
        at = end
    }
    val found = words.flatMap { word ->
        generateSequence(folded.indexOf(word)) { folded.indexOf(word, it + word.length) }.takeWhile { it >= 0 }
            .map { starts[it] to ends[it + word.length - 1] }
    }
    val marks = mutableListOf<Pair<Int, Int>>()
    for ((start, end) in found.sortedBy { it.first }) {
        val last = marks.lastOrNull()
        if (last != null && start <= last.second) {
            marks[marks.lastIndex] = last.first to maxOf(last.second, end)
        } else {
            marks += start to end
        }
    }
    return marks
}

// The first lines with one of the words, without the marks at their start, and cut to what is around the word
fun linesWith(lines: List<String>, words: List<String>): List<String> = lines.asSequence()
    .map { it.replaceFirst(LINE_START, "") }
    .filter { line -> fold(line).let { folded -> words.any { it in folded } } }
    .take(MAX_LINES)
    .map { line ->
        val first = marksIn(line, words).first().first
        val space = if (first > 40) line.indexOf(' ', first - 40) else -1
        val start = if (first <= 40) 0 else if (space in 0..<first) space + 1 else first
        (if (start > 0) "…" else "") + line.drop(start).take(MAX_CHARS).dropLastWhile { it.isHighSurrogate() }
    }
    .toList()
