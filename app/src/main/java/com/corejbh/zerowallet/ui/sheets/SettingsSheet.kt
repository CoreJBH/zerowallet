package com.corejbh.zerowallet.ui.sheets

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.FileProvider
import com.corejbh.zerowallet.WalletViewModel
import com.corejbh.zerowallet.core.Authorization
import com.corejbh.zerowallet.core.BackupTransfer
import com.corejbh.zerowallet.core.AutoBackupFolder
import com.corejbh.zerowallet.core.ChannelBackup
import com.corejbh.zerowallet.core.ChannelBackupExport
import com.corejbh.zerowallet.core.ChainNetwork
import com.corejbh.zerowallet.core.DeviceLockSettings
import com.corejbh.zerowallet.core.Fmt
import com.corejbh.zerowallet.core.SensitiveClipboard
import com.corejbh.zerowallet.core.SecureStore
import com.corejbh.zerowallet.core.WalletState
import com.corejbh.zerowallet.ui.components.Banner
import com.corejbh.zerowallet.ui.components.GhostButton
import com.corejbh.zerowallet.ui.components.LabelRow
import com.corejbh.zerowallet.ui.components.PrimaryButton
import com.corejbh.zerowallet.ui.components.SectionLabel
import com.corejbh.zerowallet.ui.components.SheetHeader
import com.corejbh.zerowallet.ui.components.WalletSheet
import com.corejbh.zerowallet.ui.components.WalletTextField
import com.corejbh.zerowallet.ui.theme.Pal
import kotlinx.coroutines.launch

/** Settings: network, Esplora endpoint, gossip source, node identity, seed and wipe. */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun SettingsSheet(
    vm: WalletViewModel,
    state: WalletState,
    lockAvailable: Boolean,
    onBackup: () -> Unit,
    onOpenRestore: () -> Unit,
    authorization: Authorization,
    /** The sheet was opened from the home screen's backup strip: show the card first. */
    focusBackup: Boolean = false,
    onClose: () -> Unit
) {
    var esplora by remember(state.esploraUrl) { mutableStateOf(state.esploraUrl) }
    var esploraError by remember { mutableStateOf<String?>(null) }
    var confirmWipe by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }
    var backupNote by remember { mutableStateOf<String?>(null) }
    var backupError by remember { mutableStateOf<String?>(null) }
    var wiping by remember { mutableStateOf(false) }
    var wipeError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val transfer by BackupTransfer.state.collectAsStateWithLifecycle()
    val backupRequester = remember { BringIntoViewRequester() }
    val folder = remember(context) { AutoBackupFolder(context.applicationContext) }
    // The age of the last backup is shown against the moment the sheet opened; a snapshot is
    // judged in days, so a second one way or the other is not what this screen is for.
    val nowEpochSecs = remember { System.currentTimeMillis() / 1000L }

    // Opened from the home strip: the backup card is at the bottom of a long sheet, so the
    // sheet scrolls to it instead of leaving the user to find it.
    LaunchedEffect(focusBackup) {
        if (focusBackup) {
            kotlinx.coroutines.delay(150)
            runCatching { backupRequester.bringIntoView() }
        }
    }

    // The folder the user picked arrives through the activity-owned picker. It is stored with
    // the label the provider shows, and the grant that came with it is already persisted.
    LaunchedEffect(transfer.treeUri) {
        val uri = transfer.treeUri ?: return@LaunchedEffect
        BackupTransfer.consumeTree()
        vm.setAutoBackupFolder(uri, folder.label(uri))
        backupNote = "Automatic backups will be written to ${folder.label(uri)}."
    }

    val statusText = backupError ?: transfer.message ?: backupNote
    val statusFailed = backupError != null || (transfer.message != null && transfer.failed)

    fun prepareBackup(share: Boolean) {
        authorization.guarded("Authenticate to save an encrypted channel backup.") {
            scope.launch {
                backupBusy = true
                backupError = null
                backupNote = null
                vm.exportChannelBackup()
                    .onSuccess { export ->
                        if (share) {
                            runCatching { shareBackup(context, export) }
                                .onFailure { backupError = "Could not share the backup: ${it.message}" }
                            backupNote = "Handed over: ${export.manifest.channelCount} channels, sealed with " +
                                "your recovery phrase. This phone cannot see whether the other app kept " +
                                "it, so this does not count as backed up."
                        } else if (!BackupTransfer.requestSave(export)) {
                            backupError = "The file picker is not available right now"
                        }
                    }
                    .onFailure { backupError = it.message ?: "The backup could not be prepared" }
                backupBusy = false
            }
        }
    }

    /**
     * `Test backup`: a real file in the folder, read back and opened again. It is the only
     * way to know before the phone is gone that the copy which exists can be restored.
     */
    fun runTestBackup() {
        authorization.guarded("Authenticate to test a channel backup.") {
            scope.launch {
                backupBusy = true
                backupError = null
                backupNote = null
                vm.testChannelBackup()
                    .onSuccess { report ->
                        backupNote = if (report.hashMatches) {
                            "Test passed: ${report.fileName} reads back identical " +
                                "(${report.channels} channels) and opens with your recovery phrase."
                        } else {
                            "The file in the folder did not read back identically."
                        }
                    }
                    .onFailure { backupError = it.message ?: "The test backup did not pass" }
                backupBusy = false
            }
        }
    }

    WalletSheet(onDismiss = onClose) {
        SheetHeader(
            title = "Settings",
            subtitle = "Everything runs on this device. Nothing is registered anywhere.",
            onClose = onClose
        )

        if (!state.backedUp) {
            Banner(
                title = "Recovery phrase not backed up",
                body = "Without your recovery phrase, a lost phone means lost funds.",
                actionLabel = "Show phrase",
                onAction = onBackup
            )
            Spacer(Modifier.height(16.dp))
        }

        SectionLabel("Node")

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Pal.Surface)
                .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
                .padding(16.dp)
        ) {
            LabelRow("Status", if (state.running) "Running" else if (state.starting) "Starting" else "Stopped")
            Spacer(Modifier.height(8.dp))
            LabelRow("Block height", state.bestHeight?.toString() ?: "—")
            Spacer(Modifier.height(8.dp))
            LabelRow(
                "Last sync",
                state.lastSyncEpochSecs?.let { Fmt.dateTime(it) } ?: "—"
            )
            Spacer(Modifier.height(8.dp))
            LabelRow("Network", state.network.title)

            Spacer(Modifier.height(12.dp))
            Text("Node id", color = Pal.TextSecondary, fontSize = 11.sp)
            Spacer(Modifier.height(4.dp))
            Text(
                state.nodeId.ifEmpty { "—" },
                color = Pal.TextPrimary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace
            )
            if (state.listeningAddresses.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Listening on", color = Pal.TextSecondary, fontSize = 11.sp)
                Spacer(Modifier.height(4.dp))
                Text(
                    state.listeningAddresses.joinToString(", "),
                    color = Pal.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            // A start that failed used to leave nothing but "Stopped" and ₿0 on screen.
            // Whatever the node said goes right here, under the status it belongs to.
            val nodeError = state.error
            if (nodeError != null && !state.running) {
                Spacer(Modifier.height(12.dp))
                Text(
                    "Could not start",
                    color = Pal.Danger,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    nodeError,
                    color = Pal.Danger,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }

            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(
                    text = "Copy id",
                    onClick = {
                        SensitiveClipboard.copy(context, state.nodeId, "Node id copied")
                    },
                    modifier = Modifier.weight(1f),
                    enabled = state.nodeId.isNotEmpty()
                )
                GhostButton(
                    text = "Sync now",
                    onClick = { vm.refresh() },
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GhostButton(
                    text = if (state.starting) "Starting…" else "Restart node",
                    onClick = { vm.restartNode() },
                    modifier = Modifier.weight(1f),
                    enabled = !state.starting
                )
                GhostButton(
                    text = "Stop node",
                    onClick = { vm.stopNode() },
                    modifier = Modifier.weight(1f),
                    enabled = state.running
                )
            }
        }

        SectionLabel("Network")

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Pal.Surface)
                .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
        ) {
            ChainNetwork.values().forEachIndexed { index, network ->
                NetworkRow(
                    network = network,
                    selected = state.network == network,
                    onClick = { vm.switchNetwork(network) }
                )
                if (index != ChainNetwork.values().lastIndex) {
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Pal.Border))
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Each network uses its own wallet store, and switching restarts the node. Test coins have no value.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )

        SectionLabel("Esplora endpoint")

        WalletTextField(
            value = esplora,
            onValueChange = { esplora = it },
            placeholder = state.network.defaultEsploraUrl,
            label = "HTTP API base URL",
            singleLine = false,
            minLines = 2
        )
        Spacer(Modifier.height(10.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton(
                text = "Save endpoint",
                onClick = {
                    esploraError = null
                    vm.setEsploraUrl(esplora).onFailure { esploraError = it.message }
                },
                modifier = Modifier.weight(1f)
            )
            GhostButton(
                text = "Use default",
                onClick = {
                    esploraError = null
                    esplora = state.network.defaultEsploraUrl
                    vm.setEsploraUrl(state.network.defaultEsploraUrl)
                },
                modifier = Modifier.weight(1f)
            )
        }
        if (esploraError != null) {
            Spacer(Modifier.height(8.dp))
            Text(esploraError ?: "", color = Pal.Danger, fontSize = 12.sp, lineHeight = 16.sp)
        } else {
            val active = state.activeEsploraUrl
            if (state.running && active != null && active != state.esploraUrl) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "In use now: $active. The endpoint above did not answer, so the node is " +
                        "reading this one instead.",
                    color = Pal.TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Only https:// endpoints are accepted. Plain http:// is allowed just for a node " +
                    "on this phone (127.0.0.1 or localhost). Saving a different endpoint restarts " +
                    "the node, so it is in use right away.",
                color = Pal.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }

        SectionLabel("Gossip")

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Pal.Surface)
                .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text("Rapid Gossip Sync", color = Pal.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.height(3.dp))
                Text(
                    if (!state.rgsSupported) {
                        // A snapshot names the chain it belongs to, and this one has no
                        // server of its own: pointing it at another chain's snapshot would
                        // mean routing from a graph of a different network.
                        state.network.title + " has no Rapid Gossip Sync server of its own, " +
                            "so this chain always learns the network from peers."
                    } else {
                        "Off: learn the network from peers over the Lightning P2P network. " +
                            "On: fetch a signed snapshot from the server for this chain instead."
                    },
                    color = Pal.TextTertiary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = state.rgsEnabled && state.rgsSupported,
                onCheckedChange = { vm.setRapidGossipSync(it) },
                enabled = state.rgsSupported,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Pal.OnAccent,
                    checkedTrackColor = Pal.Accent,
                    uncheckedThumbColor = Pal.TextSecondary,
                    uncheckedTrackColor = Pal.SurfaceElevated,
                    uncheckedBorderColor = Pal.Border
                )
            )
        }

        SectionLabel("Security")

        SwitchRow(
            title = "Lock on open",
            detail = if (lockAvailable) {
                "Off by default. When on, the app asks for your fingerprint or screen lock " +
                    "every time it opens or comes back from the background."
            } else {
                "Set a screen lock (PIN, pattern or password) on this phone to lock the wallet."
            },
            checked = state.lockOnOpen,
            enabled = lockAvailable,
            onCheckedChange = { vm.setLockOnOpen(it) }
        )
        Spacer(Modifier.height(8.dp))
        Text(
            if (lockAvailable) {
                "Sending funds, funding a channel and showing the recovery phrase always ask " +
                    "for your fingerprint or screen lock before they go ahead. The recovery " +
                    "phrase itself is sealed with a key in the Android Keystore, and where this " +
                    "phone allows it that key is bound to your screen lock, so the screen is not " +
                    "the only thing in the way: the key status below says which of the two this " +
                    "wallet has. That binding is also why opening the wallet after Android closed " +
                    "the app can ask for your screen lock even with lock-on-open off."
            } else {
                "This phone has no screen lock, so the wallet cannot confirm that it is you. " +
                    "Sending, showing the recovery phrase and wiping are blocked until you set " +
                    "one in Android settings. Receiving still works."
            },
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
        if (!lockAvailable) {
            Spacer(Modifier.height(10.dp))
            GhostButton(
                text = "Open Android security settings",
                onClick = { DeviceLockSettings.open(context) },
                modifier = Modifier.fillMaxWidth()
            )
        }
        // What the Keystore actually did with the key, read from the key itself. A wallet
        // sealed before this phone had a screen lock, or on a phone whose Keystore refused the
        // bound key, says so here instead of leaving the stronger state to be assumed.
        val protection = state.seedProtection
        if (protection != null && protection.level != SecureStore.SeedProtection.NONE) {
            val bound = protection.level == SecureStore.SeedProtection.DEVICE_LOCK
            Spacer(Modifier.height(12.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Pal.Surface)
                    .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
                    .padding(14.dp)
            ) {
                Text(
                    if (bound) {
                        "Recovery phrase key: bound to the screen lock"
                    } else {
                        "Recovery phrase key: not bound to the screen lock"
                    },
                    color = if (bound) Pal.Positive else Pal.Warning,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium
                )
                if (protection.detail != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        protection.detail,
                        color = Pal.TextTertiary,
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        // Where the node's own data lives, and what actually protects it. The phrase above is
        // sealed with a Keystore key; this store is not sealed at all, so the user should know
        // that the sandbox is the boundary rather than assume a second lock exists.
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Pal.Surface)
                .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
                .padding(14.dp)
        ) {
            Text(
                "Node data on this phone",
                color = Pal.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Channels, the on-chain wallet and the node's store live in this app's own " +
                    "storage (files/ldk-node/). While the node is stopped that store is one " +
                    "sealed file, encrypted with a key that lives in this phone's Keystore and " +
                    "cannot be copied out of it; while the node runs it has to be plain files, " +
                    "because that is what ldk-node reads. The key is not tied to your screen " +
                    "lock - the node has to start on its own - so this stops a copy of these " +
                    "files being read elsewhere, not code running inside this app's uid on a " +
                    "rooted phone. The phrase on paper, not the phone, is what you keep.",
                color = Pal.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
        Spacer(Modifier.height(10.dp))
        SwitchRow(
            title = "Block screenshots",
            detail = "Keep the wallet out of screenshots, screen recordings and the recent-apps preview.",
            checked = state.screenProtection,
            enabled = true,
            onCheckedChange = { vm.setScreenProtection(it) }
        )

        SectionLabel("Recovery")

        GhostButton(
            text = "Show recovery phrase",
            onClick = onBackup,
            modifier = Modifier.fillMaxWidth()
        )

        SectionLabel("LIGHTNING CHANNEL BACKUP")

        ChannelBackupCard(
            state = state,
            nowEpochSecs = nowEpochSecs,
            busy = backupBusy,
            statusText = statusText,
            statusFailed = statusFailed,
            onSaveNow = { prepareBackup(share = false) },
            onShare = { prepareBackup(share = true) },
            onRestore = {
                backupError = null
                onOpenRestore()
            },
            onTest = { runTestBackup() },
            onChooseFolder = {
                backupError = null
                if (!BackupTransfer.requestFolder()) {
                    backupError = "The folder picker is not available right now"
                }
            },
            onAutoEnabled = { enabled -> vm.setAutoBackupEnabled(enabled) },
            onInterval = { minutes -> vm.setAutoBackupInterval(minutes) },
            modifier = Modifier.bringIntoViewRequester(backupRequester)
        )

        Spacer(Modifier.height(24.dp))

        GhostButton(
            text = "Wipe wallet from this device",
            onClick = { confirmWipe = true },
            modifier = Modifier.fillMaxWidth(),
            danger = true
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "Deletes the encrypted seed, node database and settings from this phone. Anything still on-chain stays on-chain.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
    }

    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            containerColor = Pal.SurfaceElevated,
            titleContentColor = Pal.TextPrimary,
            textContentColor = Pal.TextSecondary,
            title = { Text("Wipe this wallet?") },
            text = {
                Column {
                    Text(
                        "You will need your recovery phrase to restore it. This cannot be undone.",
                        fontSize = 13.sp,
                        lineHeight = 18.sp
                    )
                    val failure = wipeError
                    if (failure != null) {
                        Spacer(Modifier.height(10.dp))
                        Text(failure, color = Pal.Danger, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    if (wiping) {
                        Spacer(Modifier.height(10.dp))
                        Text(
                            "Deleting the wallet and its node data…",
                            color = Pal.TextSecondary,
                            fontSize = 12.sp
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !wiping,
                    onClick = {
                        // A wipe deletes the only copy of the seed on this phone, so it asks
                        // for the same proof as a payment before it runs. The sheet closes
                        // only after the wipe answers: a delete that failed (a node that
                        // would not stop, a Keystore that would not drop its key) used to
                        // look exactly like one that worked, because the sheet was closed
                        // before the work had even started.
                        authorization.guarded("Authenticate to wipe this wallet.") {
                            scope.launch {
                                wiping = true
                                wipeError = null
                                val result = vm.wipeWallet()
                                wiping = false
                                result.onSuccess {
                                    confirmWipe = false
                                    onClose()
                                }.onFailure { failure ->
                                    wipeError = failure.message ?: "The wallet could not be wiped."
                                }
                            }
                        }
                    }
                ) {
                    Text("Wipe", color = Pal.Danger)
                }
            },
            dismissButton = {
                TextButton(enabled = !wiping, onClick = { confirmWipe = false }) {
                    Text("Cancel", color = Pal.TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    detail: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Pal.Surface)
            .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                title,
                color = if (enabled) Pal.TextPrimary else Pal.TextSecondary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(3.dp))
            Text(detail, color = Pal.TextTertiary, fontSize = 11.sp, lineHeight = 15.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked && enabled,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Pal.OnAccent,
                checkedTrackColor = Pal.Accent,
                uncheckedThumbColor = Pal.TextSecondary,
                uncheckedTrackColor = Pal.SurfaceElevated,
                uncheckedBorderColor = Pal.Border
            )
        )
    }
}

@Composable
private fun NetworkRow(network: ChainNetwork, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(16.dp)
                .clip(CircleShape)
                .background(if (selected) Pal.Accent else Color.Transparent)
                .border(1.dp, if (selected) Pal.AccentBright else Pal.Border, CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(Pal.OnAccent))
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(network.title, color = Pal.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(2.dp))
            Text(network.detail, color = Pal.TextTertiary, fontSize = 11.sp)
        }
    }
}

/**
 * Hands the sealed backup to the Android share sheet, where Google Drive, Gmail and any other
 * app can take it. The file is already in the app's cache - the export wrote it there - and
 * leaves through a FileProvider URI, so no storage permission is needed and nothing is
 * world-readable.
 *
 * Nothing is copied here, and nothing is deleted here either. The receiving app reads the
 * file after this wallet comes back to the screen, so deleting it when the chooser closes
 * would hand Drive or Gmail an empty document; the copy is removed ten minutes later, on the
 * next resume or the next export ([BackupTransfer.purgeStaleExports]), and a wipe takes the
 * whole directory. Only the URI work stays on the caller's thread, which is where the
 * activity needs it.
 */
private fun shareBackup(context: Context, export: ChannelBackupExport) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", export.file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = ChannelBackup.MIME_TYPE
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "ZeroWallet encrypted channel backup")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, "Share channel backup"))
}

