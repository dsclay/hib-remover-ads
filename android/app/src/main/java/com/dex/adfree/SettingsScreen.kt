package com.dex.adfree

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun SettingsScreen(
    settings: Settings,
    onClearData: () -> Unit,
    onDismiss: () -> Unit,
) {
    var confirmClear by remember { mutableStateOf(false) }
    Surface(modifier = Modifier.fillMaxSize(), color = GlassScrim) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Settings", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text("Done", color = Amber) }
            }

            SwitchRow(
                title = "Block ads and trackers",
                subtitle = "Blocks ad and tracker requests",
                checked = settings.blockAds,
                onChange = settings::updateBlockAds,
            )

            SwitchRow(
                title = "Boost downloads",
                subtitle = "Fetch big files with up to ${settings.connections} parallel connections",
                checked = settings.boostDownloads,
                onChange = settings::updateBoostDownloads,
            )

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = GlassFill,
                border = glassBorder(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            ) {
                Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp)) {
                    Text("Search engine", fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        Urls.ENGINES.forEach { (name, _) ->
                            Text(
                                name,
                                color = if (settings.searchEngine == name) Amber else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                fontWeight = if (settings.searchEngine == name) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { settings.updateSearchEngine(name) }
                                    .padding(vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            SwitchRow(
                title = "Data saver: block images",
                subtitle = "Pages load much faster on slow data, but show no pictures. Applies to new tabs.",
                checked = settings.blockImages,
                onChange = settings::updateBlockImages,
            )
            SwitchRow(
                title = "Data saver: block web fonts",
                subtitle = "Saves data. Some sites may show plain text where icons were.",
                checked = settings.blockFonts,
                onChange = settings::updateBlockFonts,
            )
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = GlassFill,
                border = glassBorder(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            ) {
                Column(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 8.dp)) {
                    Text("YouTube max quality", fontWeight = FontWeight.SemiBold)
                    Text(
                        "Applies to new tabs.",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                        listOf("Auto", "144p", "240p", "360p", "480p").forEach { name ->
                            Text(
                                name,
                                color = if (settings.ytQuality == name) Amber else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                                fontWeight = if (settings.ytQuality == name) FontWeight.Bold else FontWeight.Normal,
                                style = MaterialTheme.typography.labelLarge,
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { settings.updateYtQuality(name) }
                                    .padding(vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            SwitchRow(
                title = "Auto-hide bottom bar",
                subtitle = "Slides the bar away after a few seconds. Tap the handle at the bottom to bring it back.",
                checked = settings.autoHideBar,
                onChange = settings::updateAutoHideBar,
            )
            SwitchRow(
                title = "SponsorBlock",
                subtitle = "Skips sponsor and self-promo parts of YouTube videos. Applies to new tabs.",
                checked = settings.sponsorBlock,
                onChange = settings::updateSponsorBlock,
            )
            SwitchRow(
                title = "Faster page loading",
                subtitle = "Lazy-load images and frames. Applies to new tabs.",
                checked = settings.fasterLoading,
                onChange = settings::updateFasterLoading,
            )

            Surface(
                shape = RoundedCornerShape(18.dp),
                color = GlassFill,
        border = glassBorder(),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp),
            ) {
                Row(
                    Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Clear browsing data", fontWeight = FontWeight.SemiBold)
                        Text(
                            "Cookies, site storage, cache and history",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                        )
                    }
                    TextButton(onClick = { confirmClear = true }) { Text("Clear", color = Amber) }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            containerColor = GlassDialog,
            shape = RoundedCornerShape(28.dp),
            title = { Text("Clear browsing data?") },
            text = { Text("You will be signed out of websites and your history will be removed. Bookmarks are kept.") },
            confirmButton = {
                TextButton(onClick = { onClearData(); confirmClear = false }) { Text("Clear", color = Amber) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel", color = Amber) } },
        )
    }
}

@Composable
fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = GlassFill,
        border = glassBorder(),
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp),
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                )
            }
            Switch(
                checked = checked,
                onCheckedChange = onChange,
                colors = SwitchDefaults.colors(checkedTrackColor = Amber, checkedThumbColor = MaterialTheme.colorScheme.background),
            )
        }
    }
}
