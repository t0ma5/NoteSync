package notesync.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import notesync.app.data.Block
import notesync.app.data.Inline
import notesync.app.data.Item
import notesync.app.data.parseMarkdown

// Opens the note with this title
val LocalOpenNote = staticCompositionLocalOf<(String) -> Unit> { {} }

@Composable
fun MarkdownView(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    // When the task on a line is ticked. Without it they can't be.
    onTask: ((line: Int, done: Boolean) -> Unit)? = null,
) {
    val blocks = remember(text) { parseMarkdown(text) }
    Blocks(blocks, style, MaterialTheme.colorScheme.onSurface, onTask, modifier)
}

@Composable
private fun Blocks(blocks: List<Block>, style: TextStyle, color: Color, onTask: ((Int, Boolean) -> Unit)?, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, Arrangement.spacedBy(10.dp)) {
        for (block in blocks) {
            when (block) {
                is Block.Paragraph -> Text(styled(block.content), color = color, style = style)
                is Block.Heading -> Text(
                    styled(block.content),
                    Modifier.padding(top = 6.dp).semantics { heading() },
                    color,
                    style = style.copy(
                        fontWeight = FontWeight.SemiBold,
                        fontSize = style.fontSize * when (block.level) { 1 -> 1.25f; 2 -> 1.12f; else -> 1f },
                        lineHeight = style.lineHeight * if (block.level == 1) 1.2f else 1.05f,
                    ),
                )
                is Block.Code -> Box(Modifier.fillMaxWidth().background(colors.surfaceContainer).horizontalScroll(rememberScrollState()).padding(12.dp)) {
                    Text(block.text, color = color, fontFamily = FontFamily.Monospace, softWrap = false, style = MaterialTheme.typography.bodySmall)
                }
                is Block.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(Modifier.width(1.dp).fillMaxHeight().background(colors.outline))
                    Blocks(block.content, style, colors.onSurfaceVariant, onTask, Modifier.padding(start = 14.dp))
                }
                is Block.Items -> Items(block, style, color, onTask)
                Block.Rule -> HorizontalDivider(color = colors.outlineVariant)
            }
        }
    }
}

@Composable
private fun Items(list: Block.Items, style: TextStyle, color: Color, onTask: ((Int, Boolean) -> Unit)?) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        list.items.forEachIndexed { index, item ->
            Row {
                Mark(list, index, item, style, color, onTask)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(styled(item.content), color = color, style = style)
                    item.nested.forEach { Items(it, style, color, onTask) }
                }
            }
        }
    }
}

@Composable
private fun Mark(list: Block.Items, index: Int, item: Item, style: TextStyle, color: Color, onTask: ((Int, Boolean) -> Unit)?) {
    val done = item.done
    val start = list.start
    if (done == null) {
        Text(if (start == null) "•" else "${start + index}.", Modifier.widthIn(min = 20.dp).padding(end = 6.dp), color, style = style)
        return
    }
    val line = MaterialTheme.colorScheme.outline
    val label = styled(item.content).text
    Box(
        Modifier
            .toggleable(done, onTask != null && item.line != null, Role.Checkbox) { onTask!!(item.line!!, it) }
            .semantics { contentDescription = label }
            .padding(top = 5.dp, end = 10.dp)
            .size(14.dp)
            .border(1.dp, line),
        Alignment.Center,
    ) {
        if (done) {
            Box(Modifier.size(6.dp).background(line))
        }
    }
}

private val Underlined = TextLinkStyles(SpanStyle(textDecoration = TextDecoration.Underline))

@Composable
private fun styled(content: List<Inline>): AnnotatedString {
    val codeBackground = MaterialTheme.colorScheme.surfaceContainer
    val openNote = LocalOpenNote.current
    return remember(content, codeBackground, openNote) { buildAnnotatedString { add(content, codeBackground, openNote) } }
}

private fun AnnotatedString.Builder.add(content: List<Inline>, codeBackground: Color, openNote: (String) -> Unit) {
    for (part in content) {
        when (part) {
            is Inline.Text -> append(part.text)
            is Inline.Code -> withStyle(SpanStyle(fontFamily = FontFamily.Monospace, background = codeBackground)) { append(part.text) }
            is Inline.Bold -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { add(part.content, codeBackground, openNote) }
            is Inline.Italic -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { add(part.content, codeBackground, openNote) }
            is Inline.Struck -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { add(part.content, codeBackground, openNote) }
            is Inline.NoteLink -> withLink(LinkAnnotation.Clickable("note", Underlined) { openNote(part.name) }) { append(part.name) }
            is Inline.Link -> withLink(LinkAnnotation.Url(part.address, Underlined)) {
                add(part.content, codeBackground, openNote)
            }
        }
    }
}
