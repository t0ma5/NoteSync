// Small parts that several screens use
package notesync.app.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlin.math.abs
import kotlin.math.sign
import kotlinx.coroutines.launch
import notesync.app.R
import notesync.app.data.Record

val SidePadding = 20.dp

// Lines get too long to read on a tablet
fun Modifier.page() = this.widthIn(max = 720.dp).fillMaxWidth()

@Composable
fun IconAction(@DrawableRes icon: Int, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, size: Dp = 22.dp) {
    IconButton(onClick, modifier, enabled) {
        Icon(painterResource(icon), label, Modifier.size(size))
    }
}

@Composable
fun Caps(text: String, modifier: Modifier = Modifier, style: TextStyle = MaterialTheme.typography.labelMedium, color: Color = Color.Unspecified) =
    // A screen reader gets the text as it was written: it may spell out capitals
    Text(text.uppercase(), modifier.clearAndSetSemantics { this.text = AnnotatedString(text) }, color, style = style)

// Under the chosen one of several words: the two grays alone are hard to tell apart for some
@Composable
fun Modifier.lineBelow(isOn: Boolean): Modifier {
    val color = MaterialTheme.colorScheme.onSurface
    return drawBehind {
        if (isOn) {
            drawRect(color, Offset(0f, size.height + 4.dp.toPx()), Size(size.width, 2.dp.toPx()))
        }
    }
}

// A square button with a thin border; strong = the one that is meant to be pressed
@Composable
fun LineButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, strong: Boolean = false, danger: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .heightIn(min = 48.dp)
            .border(BorderStroke(1.dp, if (strong) colors.onSurface else colors.outlineVariant))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp),
        Alignment.Center,
    ) {
        Caps(text, color = if (danger) colors.error else colors.onSurface)
    }
}

// The square is small, the area that reacts is 48 high
@Composable
fun CheckSquare(row: Record, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    val label = row.text("text")
    val checked = row.flag("done")
    Box(
        Modifier
            .toggleable(checked, enabled, Role.Checkbox, onValueChange = onChange)
            .semantics { contentDescription = label }
            .size(width = 34.dp, height = 48.dp),
        Alignment.CenterStart,
    ) {
        Square(checked)
    }
}

// Only what it looks like. What is around it reacts.
@Composable
fun Square(checked: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(18.dp).border(1.dp, if (checked) colors.outlineVariant else colors.outline), Alignment.Center) {
        if (checked) {
            Box(Modifier.size(8.dp).background(colors.outline))
        }
    }
}

@Composable
fun CounterButtons(row: Record, onChange: (Long) -> Unit, enabled: Boolean = true) {
    val count = row.number("count")
    IconAction(R.drawable.ic_remove, stringResource(R.string.one_less, row.text("text")), { onChange(count - 1) }, enabled = enabled, size = 18.dp)
    Text("$count", Modifier.widthIn(min = 24.dp), style = MaterialTheme.typography.bodyLarge)
    IconAction(R.drawable.ic_add, stringResource(R.string.one_more, row.text("text")), { onChange(count + 1) }, enabled = enabled, size = 18.dp)
}

@Composable
fun PlainField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    color: Color = MaterialTheme.colorScheme.onSurface,
    singleLine: Boolean = false,
    readOnly: Boolean = false,
    keyboard: KeyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
    actions: KeyboardActions = KeyboardActions.Default,
    transformation: VisualTransformation = VisualTransformation.None,
) {
    BasicTextField(
        value,
        onChange,
        // Once there is text, a screen reader should read that
        if (value.isEmpty()) modifier.semantics { contentDescription = label } else modifier,
        readOnly = readOnly,
        textStyle = style.copy(color = color),
        keyboardOptions = keyboard,
        keyboardActions = actions,
        singleLine = singleLine,
        visualTransformation = transformation,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
        decorationBox = { field ->
            Box {
                if (value.isEmpty()) {
                    Text(placeholder, color = MaterialTheme.colorScheme.onSurfaceVariant, style = style)
                }
                field()
            }
        },
    )
}

// In boxes: with its label above, and what is wrong below. The border is stronger than other lines, so people see where to type.
@Composable
fun LineField(
    value: String,
    onChange: (String) -> Unit,
    label: String,
    keyboard: KeyboardOptions,
    actions: KeyboardActions,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.bodyLarge,
    problem: String? = null,
    transformation: VisualTransformation = VisualTransformation.None,
) {
    val colors = MaterialTheme.colorScheme
    val small = MaterialTheme.typography.bodySmall
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp)) {
        Text(label, color = colors.onSurfaceVariant, style = small)
        PlainField(
            value, onChange, label,
            modifier
                .semantics { if (problem != null) error(problem) }
                .fillMaxWidth()
                .border(1.dp, if (problem != null) colors.error else colors.outline)
                .padding(14.dp),
            style = style, singleLine = true, keyboard = keyboard, actions = actions, transformation = transformation,
        )
        if (problem != null) {
            Text(problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, colors.error, style = small)
        }
    }
}

// The text of a note. It knows where the cursor is, so something can be put there.
@Composable
fun BodyField(value: TextFieldValue, onChange: (TextFieldValue) -> Unit, label: String, placeholder: String, modifier: Modifier, readOnly: Boolean) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyLarge
    BasicTextField(
        value,
        onChange,
        if (value.text.isEmpty()) modifier.semantics { contentDescription = label } else modifier,
        readOnly = readOnly,
        textStyle = style.copy(color = colors.onSurface),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        cursorBrush = SolidColor(colors.onSurface),
        decorationBox = { field ->
            Box {
                if (value.text.isEmpty()) {
                    Text(placeholder, color = colors.onSurfaceVariant, style = style)
                }
                field()
            }
        },
    )
}

// An entry of a menu; checked: null = it can't be on or off
class Choice(@param:StringRes val text: Int, val checked: Boolean? = null, val divider: Boolean = false, val action: () -> Unit)

@Composable
fun MenuAction(@DrawableRes icon: Int, label: String, choices: () -> List<Choice>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconAction(icon, label, { open = true })
        DropdownMenu(
            open,
            { open = false },
            containerColor = MaterialTheme.colorScheme.background,
            shadowElevation = 0.dp,
            tonalElevation = 0.dp,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
            for (choice in if (open) choices() else emptyList()) {
                if (choice.divider) {
                    HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)
                }
                // Not a DropdownMenuItem: that one has a least width, which leaves short menus empty on one side
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            open = false
                            choice.action()
                        }
                        .semantics { if (choice.checked != null) toggleableState = ToggleableState(choice.checked) }
                        .heightIn(min = 48.dp)
                        .padding(horizontal = 20.dp),
                    Alignment.CenterStart,
                ) {
                    Text(stringResource(choice.text) + if (choice.checked == true) "  •" else "", style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

// A short message at the bottom. The one of Material has more space on the right than on the left.
@Composable
fun Banner(data: SnackbarData) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.padding(12.dp).widthIn(max = 600.dp).fillMaxWidth(), color = colors.inverseSurface, contentColor = colors.inverseOnSurface) {
        Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(data.visuals.message, Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 14.dp), style = MaterialTheme.typography.bodyMedium)
            data.visuals.actionLabel?.let { label ->
                Box(Modifier.clickable(role = Role.Button) { data.performAction() }.heightIn(min = 48.dp).padding(horizontal = 16.dp), Alignment.Center) {
                    // The space between letters is for capitals
                    Text(label, style = MaterialTheme.typography.labelLarge.copy(letterSpacing = 0.sp))
                }
            }
        }
    }
}

@Composable
fun ActionBox(title: String, text: String, onClose: () -> Unit, actions: List<Action>, content: @Composable () -> Unit = {}) {
    Dialog(onClose) {
        Column(
            Modifier
                // Android measures a dialog at 320 dp first and then wider. If the box followed that,
                // a text field in it would ask for a new layout without end.
                .widthIn(max = 320.dp)
                .background(MaterialTheme.colorScheme.background)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            Arrangement.spacedBy(12.dp),
        ) {
            Text(title, color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.titleMedium)
            Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            content()
            FlowRow(Modifier.fillMaxWidth().padding(top = 8.dp), Arrangement.spacedBy(8.dp, Alignment.End), Arrangement.spacedBy(8.dp)) {
                actions.forEach { LineButton(it.text, it.onClick, strong = it.strong, danger = it.danger) }
            }
        }
    }
}

@Composable
fun Question(title: String, text: String, action: String, onCancel: () -> Unit, onConfirm: () -> Unit, danger: Boolean = false, content: @Composable () -> Unit = {}) =
    ActionBox(title, text, onCancel, listOf(Action(stringResource(R.string.cancel), onClick = onCancel), Action(action, strong = true, danger = danger, onClick = onConfirm)), content)

// danger: something is lost for good
class Action(val text: String, val strong: Boolean = false, val danger: Boolean = false, val onClick: () -> Unit)

// Swiped to either side far enough, it goes away. Always the same modifiers, also when off: taking some away would
// break off a drag that is going on.
@Composable
fun Modifier.swipeAway(enabled: Boolean, onAway: () -> Unit): Modifier {
    val scope = rememberCoroutineScope()
    val offset = remember { Animatable(0f) }
    val away by rememberUpdatedState(onAway)
    val canSwipe by rememberUpdatedState(enabled)
    return pointerInput(Unit) {
        val back: () -> Unit = { scope.launch { offset.animateTo(0f) } }
        detectHorizontalDragGestures(
            onDragCancel = back,
            onDragEnd = {
                if (abs(offset.value) < size.width * 0.35f) {
                    back()
                } else {
                    scope.launch {
                        offset.animateTo(size.width * sign(offset.value), tween(120))
                        away()
                        offset.snapTo(0f)
                    }
                }
            },
        ) { change, amount ->
            if (canSwipe) {
                change.consume()
                scope.launch { offset.snapTo(offset.value + amount) }
            }
        }
    }.graphicsLayer {
        translationX = offset.value
        alpha = 1f - (abs(offset.value) / size.width.coerceAtLeast(1f)).coerceAtMost(1f)
    }
}

@Composable
fun TopRow(content: @Composable () -> Unit) {
    // Higher with large text
    Row(Modifier.page().heightIn(min = 60.dp).padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) { content() }
}
