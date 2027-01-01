package com.gohj99.wearnfc.ui.main.settings

import android.content.pm.PackageManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberOverscrollEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import com.gohj99.wearnfc.R
import com.gohj99.wearnfc.runtime.BakaSuRepair
import com.gohj99.wearnfc.runtime.KsuNfcProfileFix
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class RepairMode { Normal, Strong }

@Composable
internal fun FixNfcPage() {
    val context = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val overscrollEffect = rememberOverscrollEffect()
    val spec = rememberTransformationSpec()
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf<RepairMode?>(null) }
    var confirmStrong by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var failed by remember { mutableStateOf(false) }

    fun repair(mode: RepairMode) {
        if (running != null) return
        running = mode
        status = null
        failed = false
        scope.launch {
            try {
                val message = when (mode) {
                    RepairMode.Normal -> {
                        @Suppress("DEPRECATION")
                        val uid = context.packageManager.getApplicationInfo("com.android.nfc", 0).uid
                        val result = KsuNfcProfileFix.repair(context, uid)
                        if (result.repaired) R.string.fix_nfc_status_fixed else R.string.fix_nfc_status_ok
                    }
                    RepairMode.Strong -> {
                        val result = KsuNfcProfileFix.repairBakaSu(context)
                        if (result.repaired) R.string.fix_nfc_strong_fixed else R.string.fix_nfc_strong_ok
                    }
                }
                status = context.getString(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                status = when (e) {
                    is PackageManager.NameNotFoundException -> context.getString(R.string.fix_nfc_package_missing)
                    is BakaSuRepair.Unavailable -> context.getString(R.string.fix_nfc_unavailable)
                    is BakaSuRepair.RecoveryFailed -> context.getString(R.string.fix_nfc_recovery_failed)
                    else -> context.getString(R.string.fix_nfc_status_failed, e.message ?: e.javaClass.simpleName)
                }
            } finally {
                running = null
            }
        }
    }

    LaunchedEffect(status) {
        if (status != null) listState.animateScrollToItem(3)
    }
    ScreenScaffold(scrollState = listState, overscrollEffect = overscrollEffect) { padding ->
        TransformingLazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            rotaryScrollableBehavior = RotaryScrollableDefaults.behavior(listState),
            overscrollEffect = overscrollEffect,
            contentPadding = padding,
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            item { ListHeader { Text(stringResource(R.string.fix_nfc_title)) } }
            item {
                Button(
                    onClick = { repair(RepairMode.Normal) },
                    enabled = running == null,
                    transformation = SurfaceTransformation(spec),
                    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                    secondaryLabel = { Text(stringResource(R.string.fix_nfc_description)) },
                ) {
                    Text(stringResource(if (running == RepairMode.Normal) R.string.fix_nfc_working else R.string.fix_nfc_action))
                }
            }
            item {
                FilledTonalButton(
                    onClick = { confirmStrong = true },
                    enabled = running == null,
                    transformation = SurfaceTransformation(spec),
                    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                    secondaryLabel = { Text(stringResource(R.string.fix_nfc_strong_description)) },
                ) {
                    Text(stringResource(if (running == RepairMode.Strong) R.string.fix_nfc_working else R.string.fix_nfc_strong))
                }
            }
            status?.let { message ->
                item {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
            }
        }
    }
    AlertDialog(
        visible = confirmStrong,
        onDismissRequest = { confirmStrong = false },
        title = { Text(stringResource(R.string.fix_nfc_strong)) },
        text = { Text(stringResource(R.string.fix_nfc_strong_warning)) },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(onClick = {
                confirmStrong = false
                repair(RepairMode.Strong)
            })
        },
        dismissButton = { AlertDialogDefaults.DismissButton(onClick = { confirmStrong = false }) },
    )
}
