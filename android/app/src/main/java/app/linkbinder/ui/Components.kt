package app.linkbinder.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.ui.res.painterResource
import app.linkbinder.R
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.animation.core.animateFloat
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Design tokens: warm paper canvas, borderless white cards, one accent.
val CanvasBg = Color(0xFFF5F5F3)
val CardBg = Color.White
val Hairline = Color(0xFFE7E5E0)
val Ink = Color(0xFF1C1C1E)
val Muted = Color(0xFF6E6D6A)
val Accent = Color(0xFFC84B28)
val AccentMuted = Color(0xFFF6E6E0)
val Border = Hairline
val Subtle = Color(0xFFF5F5F3)
val Good = Color(0xFF15803D)
val Bad = Color(0xFFB91C1C)
val CardShape = RoundedCornerShape(14.dp)
val ButtonShape = RoundedCornerShape(10.dp)

private val LightColors = lightColorScheme(
    primary = Accent, onPrimary = Color.White, secondary = Ink, onSecondary = Color.White,
    background = CanvasBg, onBackground = Ink, surface = Color.White, onSurface = Ink,
    surfaceVariant = Subtle, onSurfaceVariant = Muted, outline = Hairline, outlineVariant = Hairline,
    surfaceContainer = Color.White, surfaceContainerLow = Color.White, surfaceContainerHigh = Color.White,
    surfaceContainerHighest = Subtle, secondaryContainer = AccentMuted, onSecondaryContainer = Ink,
    primaryContainer = AccentMuted, onPrimaryContainer = Ink, error = Bad,
)

@Composable
fun LinkBinderTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = LightColors, content = content)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text.uppercase(), modifier = modifier, color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
    letterSpacing = 0.6.sp,
)

/** A borderless white card on the paper canvas. */
@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth().clip(CardShape).background(CardBg), content = content)
}

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle(title, Modifier.padding(start = 4.dp, bottom = 6.dp))
        Panel { Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp), content = content) }
    }
}

/** A collapsed-by-default card; [summary] says what's inside while it's closed. */
@Composable
fun Drawer(title: String, summary: String, startOpen: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable(title) { mutableStateOf(startOpen) }
    Panel(Modifier.animateContentSize()) {
        Row(Modifier.fillMaxWidth().clickable { open = !open }.heightIn(min = 52.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Ink, fontWeight = FontWeight.Medium)
                if (!open) Text(summary, color = Muted, fontSize = 12.sp, maxLines = 1)
            }
            Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, null, tint = Muted)
        }
        if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp), content = content)
    }
}

@Composable
fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, hint: String? = null, enabled: Boolean = true,
                  indent: Int = 0) {
    Row(
        Modifier.fillMaxWidth().padding(start = indent.dp).clickable(enabled = enabled) { onChange(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = if (enabled) Ink else Muted)
            if (hint != null) Text(hint, color = Muted, fontSize = 12.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange, enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = Accent, checkedThumbColor = Color.White,
                uncheckedTrackColor = Subtle, uncheckedBorderColor = Hairline, uncheckedThumbColor = Muted),
        )
    }
}

@Composable
fun <T> SettingChoice(label: String, value: T, choices: List<T>, labelOf: (T) -> String, onSelect: (T) -> Unit,
                      enabled: Boolean = true) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { open = true }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = if (enabled) Ink else Muted)
        Text(labelOf(value), color = Muted)
        Text("  ›", color = Muted)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                choices.forEach { c ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onSelect(c); open = false }.padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = c == value, onClick = { onSelect(c); open = false })
                        Text(labelOf(c))
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Close") } },
        containerColor = Color.White,
    )
}

@Composable
fun SettingSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, step: Float,
                  format: (Float) -> String, onChange: (Float) -> Unit, enabled: Boolean = true) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, Modifier.weight(1f), color = if (enabled) Ink else Muted)
            Text(format(value), color = Muted, style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"))
        }
        val raw = (((range.endInclusive - range.start) / step).toInt() - 1).coerceAtLeast(0)
        // Many steps = a row of tick dots (ugly); snap in code instead and draw a plain track.
        val steps = if (raw > 12) 0 else raw
        Slider(value = value.coerceIn(range), onValueChange = { v ->
            onChange((Math.round(v / step) * step).coerceIn(range.start, range.endInclusive))
        }, valueRange = range, steps = steps, enabled = enabled,
            colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Hairline,
                activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent))
    }
}

@Composable
fun SettingText(label: String, value: String, onChange: (String) -> Unit, placeholder: String = "",
                password: Boolean = false, number: Boolean = false, enabled: Boolean = true) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = onChange, enabled = enabled, singleLine = true,
        label = { Text(label) }, placeholder = { if (placeholder.isNotEmpty()) Text(placeholder, color = Muted) },
        visualTransformation = if (password && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = when {
            password -> KeyboardType.Password; number -> KeyboardType.Number; else -> KeyboardType.Text
        }),
        trailingIcon = if (password) ({ TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } }) else null,
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
}

@Composable
fun Divider() = HorizontalDivider(color = Hairline, thickness = 0.5.dp)

@Composable
fun Gap(w: Int) = Spacer(Modifier.width(w.dp))


/** The black ant carrying a page (the app's mark). */
@Composable
fun AntMark(sizeDp: Int, alpha: Float = 1f, modifier: Modifier = Modifier) = Image(
    painterResource(R.drawable.ic_ant), contentDescription = null, alpha = alpha,
    modifier = modifier.size(sizeDp.dp),
)

/** While a build runs: three ants marching along the progress bar (they stand still while paused). */
@Composable
fun AntCrawl(progress: Float, paused: Boolean = false, modifier: Modifier = Modifier) {
    val t = androidx.compose.animation.core.rememberInfiniteTransition(label = "ants")
    val walk by t.animateFloat(0f, 1f, androidx.compose.animation.core.infiniteRepeatable(
        androidx.compose.animation.core.tween(3600, easing = androidx.compose.animation.core.LinearEasing)), label = "walk")
    val step by t.animateFloat(-1f, 1f, androidx.compose.animation.core.infiniteRepeatable(
        androidx.compose.animation.core.tween(160), androidx.compose.animation.core.RepeatMode.Reverse), label = "step")
    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxWidth().height(30.dp)) {
        val ant = 20.dp
        val span = maxWidth - ant
        for (k in 0 until 3) {
            val pos = if (paused) (0.1f + k * 0.12f) else (walk + k / 3f) % 1f
            val bob = if (paused) 0f else step * (if (k % 2 == 0) 1.2f else -1.2f)
            AntMark(20, modifier = Modifier.align(Alignment.TopStart).offset(x = span * pos, y = (2f + bob).dp)
                .graphicsLayer { scaleX = -1f; rotationZ = if (paused) 0f else step * 4f })
        }
        androidx.compose.material3.LinearProgressIndicator(progress = { progress }, color = Accent, trackColor = Hairline,
            modifier = Modifier.align(Alignment.BottomStart).fillMaxWidth())
    }
}
