package com.cachecleaner.app.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cachecleaner.app.AppLinks
import com.cachecleaner.app.BuildConfig
import com.cachecleaner.app.R
import com.cachecleaner.app.data.AppEntry
import com.cachecleaner.app.data.IconCache
import com.cachecleaner.app.service.RunProgress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Home screen, redesigned with HIG principles translated to Material3:
 * large-title hierarchy, grouped inset sections with headers, an 8 dp
 * spacing grid, restrained semantic color with one accent, >=48 dp touch
 * targets, and calm progress/success feedback. No fake iOS chrome: all
 * controls are native Material3 components.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    vm: HomeViewModel = viewModel(),
    onOpenWhitelist: () -> Unit
) {
    val context = LocalContext.current
    val apps by vm.apps.collectAsState()
    val totalCache by vm.totalCache.collectAsState()
    val appsWithCache by vm.appsWithCache.collectAsState()
    val loading by vm.loading.collectAsState()
    val selection by vm.selection.collectAsState()
    val turbo by vm.turbo.collectAsState()
    val includeSystemApps by vm.includeSystemApps.collectAsState()
    val running by vm.running.collectAsState()
    val progress by vm.progress.collectAsState()
    val hasUsage by vm.hasUsageAccess.collectAsState()
    val a11y by vm.a11yEnabled.collectAsState()
    val a11yConsent by vm.a11yDisclosureAccepted.collectAsState()
    val query by vm.query.collectAsState()
    val logVersion by vm.logVersion.collectAsState()
    val lastSummary by vm.lastSummary.collectAsState()
    val toastMsg by vm.toastMsg.collectAsState()
    val logLineCount by vm.logLines.collectAsState()
    val cacheThreshold by vm.cacheThreshold.collectAsState()
    var showLog by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf(AppFilter.ALL) }
    var showA11yDisclosure by remember { mutableStateOf(false) }
    var showPrivacyPending by remember { mutableStateOf(false) }

    fun openA11ySettings() {
        try {
            context.startActivity(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (_: Exception) {
        }
    }

    // One-shot toast for log export results.
    toastMsg?.let { msg ->
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_LONG).show()
        vm.consumeToast()
    }

    val visible = remember(apps, query, filter) {
        apps.filter { e ->
            (filter == AppFilter.ALL ||
                (filter == AppFilter.CACHED && e.cacheBytes > 0) ||
                (filter == AppFilter.RUNNING && e.isRunning)) &&
                (query.isBlank() ||
                    e.label.contains(query, ignoreCase = true) ||
                    e.packageName.contains(query, ignoreCase = true))
        }
    }
    @Suppress("UNUSED_VARIABLE")
    val logTick = logVersion
    val logLines = remember(logTick) { vm.logLines() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { },
                actions = {
                    IconButton(onClick = { vm.refreshAll() }, enabled = !running) {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.refresh)
                        )
                    }
                    IconButton(onClick = onOpenWhitelist) {
                        Icon(
                            Icons.Filled.Lock,
                            contentDescription = stringResource(R.string.whitelist_title)
                        )
                    }
                }
            )
        }
    ) { inner ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // ---- large title ----
                item {
                    Column(Modifier.padding(top = 8.dp, bottom = 8.dp)) {
                        Text(
                            stringResource(R.string.app_name),
                            style = MaterialTheme.typography.headlineLarge,
                            modifier = Modifier.semantics { heading() }
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.home_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // ---- overview ----
                item { SectionHeader(stringResource(R.string.section_overview)) }
                item { CacheCard(totalCache = totalCache, appsWithCache = appsWithCache, hasUsage = hasUsage) }

                // ---- setup checklist ----
                if (!hasUsage || !a11y) {
                    item { SectionHeader(stringResource(R.string.section_setup)) }
                    item {
                        SetupCard(
                            hasUsage = hasUsage,
                            a11y = a11y,
                            onGrantUsage = { vm.openUsageSettings() },
                            onOpenA11y = {
                                // Prominent disclosure + explicit agreement
                                // before sending the user to system Settings.
                                if (a11yConsent) openA11ySettings()
                                else showA11yDisclosure = true
                            }
                        )
                    }
                }

                // ---- grouped settings ----
                item { SectionHeader(stringResource(R.string.section_settings)) }
                item {
                    SettingsSection(
                        running = running,
                        turbo = turbo,
                        onTurboChange = vm::setTurbo,
                        includeSystemApps = includeSystemApps,
                        onIncludeSystemAppsChange = vm::setIncludeSystemApps,
                        cacheThreshold = cacheThreshold,
                        onThresholdChange = vm::setCacheThreshold,
                        onPrivacyPolicy = {
                            if (AppLinks.privacyPolicyPublished) {
                                try {
                                    context.startActivity(
                                        Intent(
                                            Intent.ACTION_VIEW,
                                            Uri.parse(AppLinks.PRIVACY_POLICY_URL)
                                        )
                                    )
                                } catch (_: Exception) {
                                }
                            } else {
                                showPrivacyPending = true
                            }
                        }
                    )
                }

                // ---- primary action ----
                item {
                    Spacer(Modifier.height(8.dp))
                    CleanAction(
                        running = running,
                        selectedCount = selection.size,
                        canRun = a11y && selection.isNotEmpty(),
                        onClean = vm::cleanSelected,
                        onCancel = vm::cancelRun
                    )
                }

                // ---- success card (last finished run) ----
                if (!running && lastSummary != null) {
                    item {
                        ResultCard(
                            summary = lastSummary!!,
                            onDismiss = vm::clearSummary
                        )
                    }
                }

                // ---- diagnostics log ----
                if (logLines.isNotEmpty() || running) {
                    item {
                        LogPanel(
                            lines = logLines,
                            expanded = showLog,
                            onToggle = { showLog = !showLog },
                            persistentCount = logLineCount,
                            onDownload = vm::downloadLog,
                            onShare = {
                                try {
                                    vm.shareLogIntent()?.let {
                                        context.startActivity(
                                            Intent.createChooser(it, "Share diagnostics log").apply {
                                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            }
                                        )
                                    }
                                } catch (_: Exception) {
                                }
                            }
                        )
                    }
                }

                // ---- apps ----
                item {
                    SectionHeader(
                        stringResource(R.string.section_apps) +
                            " · " + stringResource(R.string.apps_shown, visible.size) +
                            if (selection.isNotEmpty())
                                " · " + stringResource(
                                    R.string.selected_apps, selection.size
                                )
                            else ""
                    )
                }
                item {
                    OutlinedTextField(
                        value = query,
                        onValueChange = vm::setQuery,
                        modifier = Modifier.fillMaxWidth(),
                        leadingIcon = { Icon(Icons.Filled.Search, null) },
                        placeholder = { Text(stringResource(R.string.search_hint)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                }
                item {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.horizontalScroll(rememberScrollState())
                    ) {
                        FilterChip(
                            selected = filter == AppFilter.ALL,
                            onClick = { filter = AppFilter.ALL },
                            label = { Text(stringResource(R.string.filter_all)) }
                        )
                        FilterChip(
                            selected = filter == AppFilter.CACHED,
                            onClick = { filter = AppFilter.CACHED },
                            label = { Text(stringResource(R.string.filter_cached)) }
                        )
                        FilterChip(
                            selected = filter == AppFilter.RUNNING,
                            onClick = { filter = AppFilter.RUNNING },
                            label = { Text(stringResource(R.string.filter_running)) }
                        )
                        TextButton(
                            onClick = { vm.selectAllVisible(visible) },
                            enabled = !running,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(stringResource(R.string.select_all))
                        }
                        TextButton(
                            onClick = vm::clearSelection,
                            enabled = !running,
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text(stringResource(R.string.clear))
                        }
                    }
                }

                if (loading) {
                    item {
                        Box(
                            Modifier.fillMaxWidth().padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            CircularProgressIndicator()
                        }
                    }
                } else if (visible.isEmpty()) {
                    item {
                        GroupCard {
                            Box(
                                Modifier.fillMaxWidth().padding(24.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    if ((filter == AppFilter.RUNNING ||
                                            filter == AppFilter.CACHED) && !hasUsage
                                    )
                                        stringResource(R.string.no_apps_no_usage)
                                    else
                                        stringResource(R.string.no_apps),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                } else {
                    itemsIndexed(visible, key = { _, e -> e.packageName }) { index, entry ->
                        AppRow(
                            entry = entry,
                            checked = entry.packageName in selection,
                            isFirst = index == 0,
                            isLast = index == visible.lastIndex,
                            enabled = !running,
                            onToggle = { vm.toggleSelect(entry.packageName) },
                            onWhitelist = { vm.toggleWhitelist(entry.packageName) }
                        )
                    }
                }
                item { Spacer(Modifier.height(32.dp)) }
            }

            // ---- live run progress overlay ("12 of 65") ----
            progress?.let { p ->
                RunProgressOverlay(
                    progress = p,
                    title = stringResource(R.string.progress_title_cleaning),
                    onCancel = vm::cancelRun
                )
            }
        }
    }

    if (showA11yDisclosure) {
        AlertDialog(
            onDismissRequest = { showA11yDisclosure = false },
            title = { Text(stringResource(R.string.a11y_disclosure_title)) },
            text = {
                Text(
                    stringResource(R.string.a11y_disclosure_body),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showA11yDisclosure = false
                        vm.acceptA11yDisclosure()
                        openA11ySettings()
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.a11y_disclosure_agree))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showA11yDisclosure = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(R.string.a11y_disclosure_not_now))
                }
            }
        )
    }

    if (showPrivacyPending) {
        AlertDialog(
            onDismissRequest = { showPrivacyPending = false },
            title = { Text(stringResource(R.string.privacy_policy)) },
            text = { Text(stringResource(R.string.privacy_policy_pending_text)) },
            confirmButton = {
                TextButton(
                    onClick = { showPrivacyPending = false },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            }
        )
    }
}

private enum class AppFilter { ALL, CACHED, RUNNING }

/** Grouped-section header (footnote, semibold, secondary label). */
@Composable
private fun SectionHeader(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.bodySmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier
            .padding(start = 16.dp, top = 16.dp, bottom = 4.dp)
            .semantics { heading() }
    )
}

/** Inset grouped section container: surface, large radius, no elevation. */
@Composable
private fun GroupCard(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column { content() }
    }
}

/** Inset divider between grouped rows. */
@Composable
private fun GroupDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = 16.dp),
        color = MaterialTheme.colorScheme.outlineVariant
    )
}

@Composable
private fun CacheCard(totalCache: Long, appsWithCache: Int, hasUsage: Boolean) {
    GroupCard {
        Row(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painterResource(R.drawable.ic_memory),
                contentDescription = null,
                modifier = Modifier.size(32.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.cache_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    // Without usage access every app reports 0 cache and
                    // the threshold filter is bypassed: never present the
                    // list as "apps with cache" in that state.
                    if (!hasUsage) stringResource(R.string.cache_needs_usage)
                    else stringResource(
                        R.string.cache_stats, appsWithCache, formatBytes(totalCache)
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (hasUsage) {
                Text(
                    formatBytes(totalCache),
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun SetupCard(
    hasUsage: Boolean,
    a11y: Boolean,
    onGrantUsage: () -> Unit,
    onOpenA11y: () -> Unit
) {
    GroupCard {
        SetupRow(
            done = hasUsage,
            text = stringResource(R.string.setup_usage),
            actionText = stringResource(R.string.grant),
            onAction = onGrantUsage
        )
        GroupDivider()
        SetupRow(
            done = a11y,
            text = stringResource(R.string.setup_a11y),
            actionText = stringResource(R.string.open_settings),
            onAction = onOpenA11y
        )
    }
}

@Composable
private fun SetupRow(done: Boolean, text: String, actionText: String, onAction: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Icon(
            if (done) Icons.Filled.CheckCircle else Icons.Filled.Warning,
            contentDescription = null,
            tint = if (done) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium
        )
        if (!done) {
            TextButton(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(actionText)
            }
        }
    }
}

@Composable
private fun SettingsSection(
    running: Boolean,
    turbo: Boolean,
    onTurboChange: (Boolean) -> Unit,
    includeSystemApps: Boolean,
    onIncludeSystemAppsChange: (Boolean) -> Unit,
    cacheThreshold: Long,
    onThresholdChange: (Long) -> Unit,
    onPrivacyPolicy: () -> Unit
) {
    GroupCard {
        SwitchRow(
            title = stringResource(R.string.turbo_title),
            desc = stringResource(R.string.turbo_desc),
            checked = turbo,
            enabled = !running,
            onCheckedChange = onTurboChange
        )
        GroupDivider()
        SwitchRow(
            title = stringResource(R.string.include_system_apps_title),
            desc = stringResource(R.string.include_system_apps_desc),
            checked = includeSystemApps,
            enabled = !running,
            onCheckedChange = onIncludeSystemAppsChange
        )
        GroupDivider()
        ThresholdRow(
            selected = cacheThreshold,
            enabled = !running,
            onSelect = onThresholdChange
        )
        GroupDivider()
        // About rows live in the same grouped section.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(onClick = onPrivacyPolicy)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                stringResource(R.string.privacy_policy),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            if (!AppLinks.privacyPolicyPublished) {
                Text(
                    stringResource(R.string.privacy_policy_pending),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.width(4.dp))
            }
            Icon(
                Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        GroupDivider()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .padding(horizontal = 16.dp, vertical = 8.dp)
        ) {
            Text(
                stringResource(R.string.version_label),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.weight(1f)
            )
            Text(
                BuildConfig.VERSION_NAME,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    desc: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange
            )
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun CleanAction(
    running: Boolean,
    selectedCount: Int,
    canRun: Boolean,
    onClean: () -> Unit,
    onCancel: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (running) {
            Button(
                onClick = onCancel,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error
                )
            ) {
                Icon(painterResource(R.drawable.ic_stop), null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.cancel_run))
            }
        } else {
            Button(
                onClick = onClean,
                enabled = canRun,
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                shape = RoundedCornerShape(14.dp)
            ) {
                Icon(Icons.Filled.PlayArrow, null)
                Spacer(Modifier.width(8.dp))
                Text(
                    if (selectedCount > 0)
                        stringResource(R.string.clean_n_apps, selectedCount)
                    else
                        stringResource(R.string.clean_apps),
                    style = MaterialTheme.typography.labelLarge
                )
            }
            if (selectedCount == 0) {
                Text(
                    stringResource(R.string.select_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
            }
        }
    }
}

@Composable
private fun ThresholdRow(
    selected: Long,
    enabled: Boolean,
    onSelect: (Long) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val options = listOf(
        0L to stringResource(R.string.threshold_off),
        100L * 1024L to stringResource(R.string.threshold_100k),
        1024L * 1024L to stringResource(R.string.threshold_1m),
        5L * 1024L * 1024L to stringResource(R.string.threshold_5m),
        10L * 1024L * 1024L to stringResource(R.string.threshold_10m)
    )
    val currentLabel = options.firstOrNull { it.first == selected }?.second
        ?: stringResource(R.string.threshold_1m)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.threshold_title),
                style = MaterialTheme.typography.bodyLarge
            )
            Text(
                stringResource(R.string.threshold_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Box {
            TextButton(
                onClick = { expanded = true },
                enabled = enabled,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                Text(currentLabel)
                Icon(Icons.Filled.ArrowDropDown, null)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false }
            ) {
                options.forEach { (bytes, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            expanded = false
                            onSelect(bytes)
                        }
                    )
                }
            }
        }
    }
}

/**
 * Calm progress overlay during a run: title, "12 of 65" count, current
 * app, determinate progress bar, and a cancel button.
 */
@Composable
private fun RunProgressOverlay(
    progress: RunProgress.State,
    title: String,
    onCancel: () -> Unit
) {
    val total = progress.total.coerceAtLeast(1)
    val done = progress.done.coerceIn(0, total)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.4f)),
        contentAlignment = Alignment.Center
    ) {
        Card(
            modifier = Modifier
                .padding(horizontal = 32.dp)
                .fillMaxWidth(),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surface
            ),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp)
        ) {
            Column(
                modifier = Modifier.padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(R.string.progress_apps_done, done, total),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    progress.currentLabel ?: "",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(4.dp))
                LinearProgressIndicator(
                    progress = { done.toFloat() / total.toFloat() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                )
                TextButton(
                    onClick = onCancel,
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(
                        stringResource(R.string.cancel_run),
                        color = MaterialTheme.colorScheme.error,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }
    }
}

@Composable
private fun ResultCard(summary: RunSummary, onDismiss: () -> Unit) {
    GroupCard {
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.tertiary,
                        modifier = Modifier.size(28.dp)
                    )
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        if (summary.cleaned == 1) stringResource(R.string.result_1_cleaned)
                        else stringResource(R.string.result_n_cleaned, summary.cleaned),
                        style = MaterialTheme.typography.titleLarge
                    )
                    Text(
                        stringResource(
                            R.string.result_subtitle,
                            (summary.durationMs / 1000).toInt(),
                            if (summary.turbo) stringResource(R.string.turbo_suffix) else ""
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = stringResource(R.string.dismiss),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                ResultStat(
                    value = "${summary.cleaned}",
                    label = stringResource(R.string.stat_cleaned)
                )
                ResultStat(
                    value = "≈${formatBytes(summary.cacheFreedBytes)}",
                    label = stringResource(R.string.stat_cache_freed)
                )
                ResultStat(
                    value = "${summary.durationMs / 1000}s",
                    label = stringResource(R.string.stat_time)
                )
            }
            if (summary.failed > 0 || summary.skipped > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${summary.failed} failed • ${summary.skipped} skipped",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ResultStat(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            value,
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            maxLines = 1
        )
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun LogPanel(
    lines: List<String>,
    expanded: Boolean,
    onToggle: () -> Unit,
    persistentCount: Long,
    onDownload: () -> Unit,
    onShare: () -> Unit
) {
    GroupCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .clickable(onClick = onToggle)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(R.string.run_log, lines.size),
                    style = MaterialTheme.typography.bodyLarge
                )
                if (persistentCount > 0) {
                    Text(
                        stringResource(R.string.diagnostics_saved, persistentCount.toInt()),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp
                else Icons.Filled.KeyboardArrowDown,
                contentDescription = stringResource(
                    if (expanded) R.string.collapse_log else R.string.expand_log
                ),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = onDownload,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.diagnostics_download))
            }
            OutlinedButton(
                onClick = onShare,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp)
            ) {
                Text(stringResource(R.string.diagnostics_share))
            }
        }
        Spacer(Modifier.height(12.dp))
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 16.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val tail = lines.takeLast(60)
                for (line in tail) {
                    Text(
                        line,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

/**
 * One row of the grouped inset app list: surface background, rounded
 * corners only on the first/last row, inset divider between rows.
 */
@Composable
private fun AppRow(
    entry: AppEntry,
    checked: Boolean,
    isFirst: Boolean,
    isLast: Boolean,
    enabled: Boolean = true,
    onToggle: () -> Unit,
    onWhitelist: () -> Unit
) {
    val shape = RoundedCornerShape(
        topStart = if (isFirst) 16.dp else 0.dp,
        topEnd = if (isFirst) 16.dp else 0.dp,
        bottomStart = if (isLast) 16.dp else 0.dp,
        bottomEnd = if (isLast) 16.dp else 0.dp
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (checked) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surface
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 56.dp)
                .toggleable(
                    value = checked,
                    enabled = enabled,
                    role = Role.Checkbox,
                    onValueChange = { onToggle() }
                )
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIcon(packageName = entry.packageName)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    entry.label,
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    statusText(entry),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (entry.isRunning) MaterialTheme.colorScheme.tertiary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onWhitelist, enabled = enabled) {
                Icon(
                    Icons.Filled.Lock,
                    contentDescription = stringResource(R.string.whitelist_action),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Checkbox(checked = checked, onCheckedChange = null)
        }
        if (!isLast) {
            HorizontalDivider(
                modifier = Modifier.padding(start = 68.dp),
                color = MaterialTheme.colorScheme.outlineVariant
            )
        }
    }
}

@Composable
private fun statusText(entry: AppEntry): String {
    val cache = if (entry.cacheBytes > 0)
        formatBytes(entry.cacheBytes)
    else
        stringResource(R.string.cache_none)
    val state = if (entry.isRunning)
        stringResource(R.string.status_running)
    else
        stringResource(R.string.status_not_running)
    return "$state • $cache"
}

@Composable
private fun AppIcon(packageName: String) {
    val context = LocalContext.current
    var imageBitmap by remember(packageName) { mutableStateOf<ImageBitmap?>(null) }
    // Icons load lazily, off the UI thread, through the shared IconCache:
    // loading every installed app's icon eagerly at list time kept the home
    // screen on its spinner for minutes and ANR'd the CI emulator (runs
    // 94/95). Visible rows fill in as their icons arrive; the placeholder
    // shows until then. Rasterization also happens off the UI thread.
    LaunchedEffect(packageName) {
        imageBitmap = withContext(Dispatchers.IO) {
            IconCache.get(context.packageManager, packageName)?.toBitmap()?.asImageBitmap()
        }
    }
    if (imageBitmap != null) {
        Image(
            bitmap = imageBitmap!!,
            contentDescription = null,
            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(9.dp))
        )
    } else {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

private fun Drawable.toBitmap(): Bitmap? {
    return try {
        if (this is BitmapDrawable && bitmap != null) return bitmap
        val w = intrinsicWidth.takeIf { it > 0 } ?: 96
        val h = intrinsicHeight.takeIf { it > 0 } ?: 96
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        setBounds(0, 0, canvas.width, canvas.height)
        draw(canvas)
        bmp
    } catch (_: Exception) {
        null
    }
}
