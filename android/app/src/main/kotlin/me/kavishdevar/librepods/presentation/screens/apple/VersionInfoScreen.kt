/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.firmware.AirPodsFirmwareChecker
import me.kavishdevar.librepods.firmware.ComponentFirmwareStatus
import me.kavishdevar.librepods.firmware.FirmwareCheckResult
import me.kavishdevar.librepods.presentation.components.primitives.MaterialButtonStyle
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.services.LibrePodsService

@Composable
fun VersionScreen(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val backdrop = rememberLayerBackdrop()
    val debugMode = LocalDebugMode.current
    val uiState by viewModel.uiState.collectAsState()
    val liveLogs by AirPodsFirmwareChecker.liveLogs.collectAsState()
    val metadata = uiState.metadata

    val appleDevice = remember(metadata.serialNumber) {
        val devices = LibrePodsService.instance?.devices?.value?.values
            ?.filterIsInstance<AppleDevice>()
            .orEmpty()
        devices.firstOrNull {
            metadata.serialNumber.isNotBlank() &&
                it.metadata.value.serialNumber == metadata.serialNumber
        } ?: devices.firstOrNull { it.connectionState.value == ConnectionState.CONNECTED }
            ?: devices.firstOrNull()
    }

    var isChecking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<FirmwareCheckResult?>(null) }

    fun runCheck(forceRefresh: Boolean) {
        if (isChecking) return
        isChecking = true
        scope.launch {
            try {
                result = AirPodsFirmwareChecker.checkFirmware(
                    context = context,
                    device = appleDevice,
                    fallbackMetadata = metadata,
                    macKey = appleDevice?.macAddress?.value,
                    forceCatalogRefresh = forceRefresh
                )
            } finally {
                isChecking = false
            }
        }
    }

    LaunchedEffect(appleDevice, metadata.modelNumber) {
        runCheck(forceRefresh = false)
    }

    StyledScaffold(
        title = stringResource(R.string.version),
        navigateBack = navigateBack
    ) { topPadding, bottomPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(modifier = Modifier.height(topPadding))

            // Firmware Update Status Banner
            FirmwareUpdateStatusCard(
                isChecking = isChecking,
                result = result,
                onRecheck = { runCheck(forceRefresh = true) },
                backdrop = backdrop
            )

            // AirPods & Charging Case Versions (Vertical orientation so Liquid Glass never squeezes title!)
            result?.let { res ->
                StyledList(title = "Firmware Status") {
                    styledListItem(
                        contentText = res.buds.title,
                        supportingText = formatComponentSummary(res.buds),
                        orientation = StyledListItemOrientation.Vertical,
                        enabled = false
                    )
                    res.case?.let { caseInfo ->
                        styledListItem(
                            contentText = caseInfo.title,
                            supportingText = formatComponentSummary(caseInfo),
                            orientation = StyledListItemOrientation.Vertical,
                            enabled = false
                        )
                    }
                }

                val hint = res.buds.hint ?: res.case?.hint
                if (!hint.isNullOrBlank()) {
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 6.dp)
                    )
                }
            }

            // Live Debug Log (only shown when Debug Mode is enabled)
            if (debugMode) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Live Debug Log (${liveLogs.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            StyledButton(
                                onClick = { AirPodsFirmwareChecker.clearLogs() },
                                backdrop = backdrop,
                                materialButtonStyle = MaterialButtonStyle.Outlined
                            ) {
                                Text("Clear")
                            }
                        }
                        SelectionContainer {
                            Text(
                                text = if (liveLogs.isEmpty()) {
                                    "No log entries yet."
                                } else {
                                    liveLogs.joinToString("\n")
                                },
                                fontFamily = FontFamily.Monospace,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(bottomPadding + 12.dp))
        }
    }
}

@Composable
private fun FirmwareUpdateStatusCard(
    isChecking: Boolean,
    result: FirmwareCheckResult?,
    onRecheck: () -> Unit,
    backdrop: com.kyant.backdrop.backdrops.LayerBackdrop
) {
    val containerColor = when {
        result?.anyUpdateAvailable == true -> MaterialTheme.colorScheme.primaryContainer
        result?.errorMessage != null -> MaterialTheme.colorScheme.errorContainer
        else -> MaterialTheme.colorScheme.secondaryContainer
    }
    val contentColor = when {
        result?.anyUpdateAvailable == true -> MaterialTheme.colorScheme.onPrimaryContainer
        result?.errorMessage != null -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSecondaryContainer
    }

    Surface(
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            when {
                isChecking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.5.dp,
                            color = contentColor
                        )
                        Text(
                            text = "Checking AirPods & Charging Case firmware…",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = contentColor
                        )
                    }
                }
                result?.anyUpdateAvailable == true -> {
                    Text(
                        text = "Firmware Update Available",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor
                    )
                    val targetBuild = result.buds.latestBuild ?: result.case?.latestBuild ?: ""
                    Text(
                        text = buildString {
                            if (targetBuild.isNotBlank()) {
                                append("Apple firmware $targetBuild is available. ")
                            }
                            append(
                                "To update, place both AirPods in the Charging Case, connect the Case to power, " +
                                    "and keep it connected to an Apple device for about 30 minutes."
                            )
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor
                    )
                }
                result?.errorMessage != null -> {
                    Text(
                        text = "Update Check Unavailable",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor
                    )
                    Text(
                        text = result.errorMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor
                    )
                }
                result?.allUpToDate == true -> {
                    Text(
                        text = "Firmware Up to Date",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor
                    )
                    val latest = result.buds.latestBuild ?: result.case?.latestBuild
                    Text(
                        text = if (latest != null) {
                            "Your ${result.modelName} are running the latest Apple firmware ($latest)."
                        } else {
                            "Your ${result.modelName} are up to date."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor
                    )
                }
                else -> {
                    Text(
                        text = "Firmware Update Checker",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = contentColor
                    )
                    Text(
                        text = "Connect your AirPods to read their current firmware and compare with Apple's catalog.",
                        style = MaterialTheme.typography.bodySmall,
                        color = contentColor
                    )
                }
            }

            if (!isChecking) {
                StyledButton(
                    onClick = onRecheck,
                    backdrop = backdrop,
                    materialButtonStyle = MaterialButtonStyle.Filled
                ) {
                    Text("Check for Updates")
                }
            }
        }
    }
}

private fun formatComponentSummary(info: ComponentFirmwareStatus): String = buildString {
    val cur = info.installedBuild ?: "Unknown"
    append("Installed: $cur")
    if (!info.installedDetail.isNullOrBlank() && info.installedDetail != cur) {
        append(" (${info.installedDetail})")
    }
    if (!info.latestBuild.isNullOrBlank()) {
        append(" · Latest: ${info.latestBuild}")
    }
    when {
        info.updateAvailable -> append(" · Update available")
        info.isUpToDate -> append(" · Up to date")
    }
}
