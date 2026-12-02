package app.linkbinder.ui

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material3.OutlinedCard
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val Ink = Color(0xFF111827)
val Muted = Color(0xFF6B7280)
val Border = Color(0xFFE5E7EB)
val Subtle = Color(0xFFF9FAFB)
val Good = Color(0xFF15803D)
val Bad = Color(0xFFB91C1C)

private val LightColors = lightColorScheme(
    primary = Ink, onPrimary = Color.White, secondary = Ink, onSecondary = Color.White,
    background = Color.White, onBackground = Ink, surface = Color.White, onSurface = Ink,
    surfaceVariant = Subtle, onSurfaceVariant = Muted, outline = Border, outlineVariant = Border,
    surfaceContainer = Color.White, surfaceContainerLow = Color.White, surfaceContainerHigh = Subtle,
    surfaceContainerHighest = Subtle, secondaryContainer = Color(0xFFEEF0F3), onSecondaryContainer = Ink,
    primaryContainer = Color(0xFFEEF0F3), onPrimaryContainer = Ink, error = Bad,
)

@Composable
fun LinkBinderTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = LightColors, content = content)

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) = Text(
    text.uppercase(), modifier = modifier, color = Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
    letterSpacing = 0.6.sp,
)

@Composable
fun Group(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        SectionTitle(title, Modifier.padding(start = 4.dp, bottom = 6.dp))
        OutlinedCard(
            shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, Border),
            modifier = Modifier.fillMaxWidth(),
        ) { Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), content = content) }
    }
}

@Composable
fun SettingSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, hint: String? = null, enabled: Boolean = true) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled) { onChange(!checked) }.padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, color = if (enabled) Ink else Muted)
            if (hint != null) Text(hint, color = Muted, fontSize = 12.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange, enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = Ink, checkedThumbColor = Color.White,
                uncheckedTrackColor = Subtle, uncheckedBorderColor = Border, uncheckedThumbColor = Muted),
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
            Text(format(value), color = Muted)
        }
        val raw = (((range.endInclusive - range.start) / step).toInt() - 1).coerceAtLeast(0)
        // Many steps = a row of tick dots (ugly); snap in code instead and draw a plain track.
        val steps = if (raw > 12) 0 else raw
        Slider(value = value.coerceIn(range), onValueChange = { v ->
            onChange((Math.round(v / step) * step).coerceIn(range.start, range.endInclusive))
        }, valueRange = range, steps = steps, enabled = enabled)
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
fun Divider() = HorizontalDivider(color = Border)

@Composable
fun Gap(w: Int) = Spacer(Modifier.width(w.dp))

