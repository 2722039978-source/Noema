package dev.noema.app

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import dev.noema.storage.CredentialBinding
import dev.noema.web.SearchEndpoint
import dev.noema.web.SearchProvider
import java.net.URI

@Composable
internal fun WebSearchSettings(app: NoemaApplication) {
    var selected by remember { mutableStateOf(app.searchSettings.endpoint()) }
    var menu by remember { mutableStateOf(false) }
    var provider by remember { mutableStateOf(selected?.provider) }
    var url by remember { mutableStateOf(selected?.takeIf { it.provider == SearchProvider.SearXNG }?.url.orEmpty()) }
    val candidate = provider?.let { p -> runCatching { SearchEndpoint(p, p.fixedUrl ?: url.trim()) }.getOrNull() }
    Column {
        Text(stringResource(R.string.ui_web_search))
        TextButton(onClick = { menu = true }) { Text(searchProviderLabel(provider)) }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            (listOf(null) + SearchProvider.entries).forEach { p ->
                DropdownMenuItem(text = { Text(searchProviderLabel(p)) }, onClick = { provider = p; menu = false })
            }
        }
        if (provider == SearchProvider.SearXNG) OutlinedTextField(url, { url = it.take(4096) },
            singleLine = true, label = { Text(stringResource(R.string.ui_public_https_search_endpoint_including_search)) })
        TextButton(enabled = (provider == null || candidate != null) && candidate != selected, onClick = {
            app.searchSettings.save(candidate)
            app.skills.installWeb(app.artifacts, app.credentials, app.searchSettings)
            selected = candidate
        }) { Text(stringResource(R.string.ui_save_search_settings)) }
        selected?.takeIf { it == candidate && it.provider != SearchProvider.SearXNG }?.let {
            CredentialEditor(CredentialBinding.forSearch(it.provider.name, URI(it.url)), app.credentials)
        }
    }
}


@Composable
private fun searchProviderLabel(provider: SearchProvider?) = stringResource(when (provider) {
    SearchProvider.Tavily -> R.string.provider_tavily
    SearchProvider.Brave -> R.string.provider_brave
    SearchProvider.Serper -> R.string.provider_serper
    SearchProvider.SearXNG -> R.string.provider_searxng
    null -> R.string.label_close_search
})
