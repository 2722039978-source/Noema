package dev.noema.app

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.noema.design.IconGlyph
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography

@Composable
internal fun ConnectionOverview(
    app: NoemaApplication,
    onBack: () -> Unit,
    modelSettings: @Composable () -> Unit,
    mcpSettings: @Composable () -> Unit,
) {
    SettingsPage(stringResource(R.string.ui_models_and_remote_mcp), onBack) {
        modelSettings()
        HorizontalDivider(color = NoemaColors.Hairline)
        mcpSettings()
        HorizontalDivider(color = NoemaColors.Hairline)
        WebSearchSettings(app)
        HorizontalDivider(color = NoemaColors.Hairline)
        DeviceSettingsContent(app.calendar)
        HorizontalDivider(color = NoemaColors.Hairline)
        TaskNotificationSettings()
    }
}

@Composable
internal fun SettingsPage(
    title: String,
    onBack: () -> Unit,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    body: @Composable ColumnScope.() -> Unit,
) {
    val labelContext = androidx.compose.ui.platform.LocalContext.current
    Column(
        Modifier.fillMaxSize().background(NoemaColors.Canvas).windowInsetsPadding(WindowInsets.safeDrawing),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(
            Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.semantics { contentDescription = labelContext.getString(R.string.detail_back) }) {
                IconGlyph(NoemaIcon.ArrowBack)
            }
            Text(title, Modifier.semantics { heading() }, style = NoemaTypography.Title, color = NoemaColors.Ink)
        }
        HorizontalDivider(color = NoemaColors.Hairline)
        Column(
            Modifier.weight(1f).widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(NoemaSpacing.Content),
            verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Content),
            content = body,
        )
        if (footer != null) {
            HorizontalDivider(color = NoemaColors.Hairline)
            Column(
                Modifier.widthIn(max = NoemaSpacing.ReadingWidth).fillMaxWidth().padding(NoemaSpacing.Content),
                verticalArrangement = Arrangement.spacedBy(NoemaSpacing.Small),
                content = footer,
            )
        }
    }
}
