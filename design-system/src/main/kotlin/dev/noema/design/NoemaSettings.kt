package dev.noema.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

enum class StatusTone(private val lightBackground: Color, private val lightForeground: Color,
    private val darkBackground: Color, private val darkForeground: Color) {
    Active(Color(0xFFEEF0FF), Color(0xFF4338CA), Color(0xFF34314C), Color(0xFFCAC4FF)),
    Ready(Color(0xFFEAF7EF), Color(0xFF14613B), Color(0xFF173B2B), Color(0xFFA1E5B8)),
    Pending(Color(0xFFFFF6E5), Color(0xFF8A5300), Color(0xFF40331F), Color(0xFFFFD793)),
    Danger(Color(0xFFFDECEF), Color(0xFFA72C3B), Color(0xFF48252E), Color(0xFFFFB4BE)),
    Neutral(Color(0xFFF1F2F6), Color(0xFF4A4E59), Color(0xFF2B303C), Color(0xFFD4D7E0));

    val background @Composable get() = background(NoemaColors.dark)
    internal fun background(dark: Boolean) = if (dark) darkBackground else lightBackground
    val foreground @Composable get() = foreground(NoemaColors.dark)
    internal fun foreground(dark: Boolean) = if (dark) darkForeground else lightForeground
}

@Composable
fun StatusPill(label: String, tone: StatusTone, modifier: Modifier = Modifier) {
    Text(
        label,
        modifier.background(tone.background, NoemaShapes.Pill)
            .padding(horizontal = 10.dp, vertical = 3.dp),
        style = NoemaTypography.Micro,
        color = tone.foreground,
    )
}

@Composable
fun NoemaSettingsGroup(
    title: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small)) {
        if (title != null) {
            Text(
                title,
                Modifier.padding(horizontal = NoemaSpacing.ExtraSmall).semantics { heading() },
                style = NoemaTypography.Action,
                color = NoemaColors.Ink,
            )
        }
        Column(
            Modifier.fillMaxWidth().clip(NoemaShapes.Card).background(NoemaColors.Canvas)
                .border(NoemaSpacing.Hairline, NoemaColors.Hairline, NoemaShapes.Card),
            content = content,
        )
    }
}

@Composable
fun NoemaSettingsRow(
    title: String,
    subtitle: String? = null,
    icon: NoemaIcon? = null,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onClick)
    Row(
        modifier.fillMaxWidth().heightIn(min = NoemaSpacing.SettingsRow).then(action)
            .padding(horizontal = NoemaSpacing.Content, vertical = NoemaSpacing.Small),
        horizontalArrangement = Arrangement.spacedBy(NoemaSpacing.Medium),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        icon?.let { IconGlyph(it, color = NoemaColors.InkMuted) }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = NoemaTypography.Action, color = NoemaColors.Ink)
            subtitle?.let { Text(it, style = NoemaTypography.Micro, color = NoemaColors.InkMuted) }
        }
        trailing()
        if (onClick != null) IconGlyph(NoemaIcon.ChevronRight)
    }
}

@Composable
fun NoemaSettingsDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(modifier.padding(horizontal = NoemaSpacing.Content), color = NoemaColors.Hairline)
}

enum class NoemaActionVariant { Primary, Outlined, Danger }

@Composable
fun NoemaAction(
    label: String,
    onClick: () -> Unit,
    variant: NoemaActionVariant = NoemaActionVariant.Outlined,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val shape = NoemaShapes.Control
    if (variant == NoemaActionVariant.Outlined) {
        OutlinedButton(
            onClick = onClick,
            modifier = modifier.heightIn(min = NoemaSpacing.TouchTarget),
            enabled = enabled,
            shape = shape,
            border = BorderStroke(NoemaSpacing.Hairline, NoemaColors.Hairline),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = NoemaColors.Ink),
        ) { Text(label) }
    } else {
        val colors = if (variant == NoemaActionVariant.Danger) {
            ButtonDefaults.buttonColors(
                containerColor = StatusTone.Danger.background,
                contentColor = StatusTone.Danger.foreground,
            )
        } else {
            ButtonDefaults.buttonColors(containerColor = NoemaColors.Focus, contentColor = NoemaColors.Canvas)
        }
        Button(
            onClick = onClick,
            modifier = modifier.heightIn(min = NoemaSpacing.TouchTarget),
            enabled = enabled,
            shape = shape,
            colors = colors,
        ) { Text(label) }
    }
}
