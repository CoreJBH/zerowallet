package com.corejbh.zerowallet.ui.sheets

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.corejbh.zerowallet.WalletViewModel
import com.corejbh.zerowallet.core.Authorization
import com.corejbh.zerowallet.core.BackupReview
import com.corejbh.zerowallet.core.BackupTransfer
import com.corejbh.zerowallet.core.ChannelRestoreOutcome
import com.corejbh.zerowallet.core.Fmt
import com.corejbh.zerowallet.core.RestoreStep
import com.corejbh.zerowallet.core.WalletState
import com.corejbh.zerowallet.ui.components.GhostButton
import com.corejbh.zerowallet.ui.components.LabelRow
import com.corejbh.zerowallet.ui.components.PrimaryButton
import com.corejbh.zerowallet.ui.components.SheetHeader
import com.corejbh.zerowallet.ui.components.WalletSheet
import com.corejbh.zerowallet.ui.theme.Grad
import com.corejbh.zerowallet.ui.theme.Pal
import java.io.File
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/** Where the restore flow is. Six steps, one screen each. */
private enum class RestoreStage { ENTRY, INSPECTING, REVIEW, AUTH, PROGRESS, RESULT }

/** One row of the progress checklist. */
private enum class StepState { PENDING, ACTIVE, DONE, FAILED }

/**
 * Restoring a channel backup, after a phone was lost or a wallet was moved.
 *
 * The flow is a sheet rather than a dialog because there is a story to tell: what the file
 * holds, whether it may replace this phone's data, the confirmation, five real steps while it
 * runs, and what came of it - including the case where the data is in place and the node did
 * not start yet, which is not the same as a failed restore.
 *
 * Two things are said out loud and not softened. The file cannot be opened without the same
 * 12 or 24 words, so this is not a way back into a wallet whose phrase is gone. And the app
 * cannot know whether the file is the newest state of the channels: the node signs new states
 * constantly, and a state one payment too old can cost a channel's whole balance. The user
 * has to acknowledge that before the restore is offered.
 */
@Composable
internal fun ChannelRestoreSheet(
    vm: WalletViewModel,
    state: WalletState,
    authorization: Authorization,
    onClose: () -> Unit
) {
    val transfer by BackupTransfer.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val nowEpochSecs = remember { System.currentTimeMillis() / 1_000L }

    var stage by remember { mutableStateOf(RestoreStage.ENTRY) }
    var file by remember { mutableStateOf<File?>(null) }
    var review by remember { mutableStateOf<BackupReview?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var acknowledged by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<ChannelRestoreOutcome?>(null) }
    var partialFailure by remember { mutableStateOf<String?>(null) }
    var failedAtStep by remember { mutableStateOf<RestoreStep?>(null) }
    val done = remember { mutableStateListOf<RestoreStep>() }

    val stepChannel = remember { Channel<RestoreStep>(Channel.UNLIMITED) }
    LaunchedEffect(Unit) {
        for (step in stepChannel) {
            if (!done.contains(step)) done.add(step)
        }
    }

    // The picked file arrives through the activity-owned picker, so it still lands when the
    // picker backgrounded the app. Reading it happens before anything is asked or replaced.
    LaunchedEffect(transfer.restoreFile) {
        val picked = transfer.restoreFile ?: return@LaunchedEffect
        BackupTransfer.consumeRestoreFile()
        file = picked
        error = null
        stage = RestoreStage.INSPECTING
        vm.inspectChannelBackup(picked).fold(
            onSuccess = {
                review = it
                stage = RestoreStage.REVIEW
            },
            onFailure = {
                error = it.message ?: "This backup could not be opened"
                stage = RestoreStage.RESULT
            }
        )
    }

    // The restore runs in this sheet's scope, so the sheet is not allowed to go away while
    // it does: a dismissal would cancel the work between the swap and the start.
    WalletSheet(onDismiss = { if (stage != RestoreStage.PROGRESS) onClose() }) {
        SheetHeader(
            title = "Restore channel backup",
            subtitle = "Open a .zwbackup file with this wallet's recovery phrase.",
            onClose = if (stage == RestoreStage.PROGRESS) null else onClose
        )

        when (stage) {
            RestoreStage.ENTRY -> RestoreEntry(
                currentNetwork = state.network.title,
                onChoose = {
                    error = null
                    if (!BackupTransfer.requestOpen()) {
                        error = "The file picker is not available right now"
                    }
                },
                error = error
            )

            RestoreStage.INSPECTING -> Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = Pal.AccentBright,
                        strokeWidth = 1.5.dp
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "Opening the file with your recovery phrase…",
                        color = Pal.TextSecondary,
                        fontSize = 13.sp
                    )
                }
            }

            RestoreStage.REVIEW -> {
                val opened = review
                if (opened != null) {
                    RestoreReview(
                        review = opened,
                        nowEpochSecs = nowEpochSecs,
                        acknowledged = acknowledged,
                        onAcknowledged = { acknowledged = it },
                        onContinue = {
                            stage = RestoreStage.AUTH
                            authorization.guarded(
                                reason = "Authenticate to restore a channel backup.",
                                onDenied = { stage = RestoreStage.REVIEW }
                            ) {
                                stage = RestoreStage.PROGRESS
                                scope.launch {
                                    val picked = file
                                    if (picked == null) {
                                        error = "The picked file is gone. Choose it again."
                                        stage = RestoreStage.RESULT
                                        return@launch
                                    }
                                    val result = vm.importChannelBackup(
                                        file = picked,
                                        onStep = { step -> stepChannel.trySend(step) }
                                    )
                                    result.fold(
                                        onSuccess = { restored ->
                                            outcome = restored
                                            partialFailure = restored.chainSourceFailure
                                                ?.let { it.message ?: it::class.simpleName }
                                            stage = RestoreStage.RESULT
                                        },
                                        onFailure = { failure ->
                                            failedAtStep = nextStep(done)
                                            error = failure.message ?: "The backup could not be restored"
                                            stage = RestoreStage.RESULT
                                        }
                                    )
                                }
                            }
                        },
                        onCancel = onClose
                    )
                }
            }

            RestoreStage.AUTH -> Column(Modifier.fillMaxWidth().padding(vertical = 16.dp)) {
                Text(
                    "Confirm it is you to replace this phone's channel data.",
                    color = Pal.TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
                Spacer(Modifier.height(10.dp))
                GhostButton(text = "Cancel", onClick = { stage = RestoreStage.REVIEW })
            }

            RestoreStage.PROGRESS -> RestoreProgress(done = done, failedAt = failedAtStep)

            RestoreStage.RESULT -> RestoreResult(
                outcome = outcome,
                partialFailure = partialFailure,
                error = error,
                done = done,
                failedAt = failedAtStep,
                onClose = onClose
            )
        }
    }
}

/** The first step of the checklist that is not finished. */
private fun nextStep(done: List<RestoreStep>): RestoreStep? =
    RestoreStep.entries.firstOrNull { !done.contains(it) }

@Composable
private fun RestoreEntry(currentNetwork: String, onChoose: () -> Unit, error: String?) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            "Open channels live only on the phone that had them. A channel backup is a copy " +
                "of that node's channel data, sealed with the wallet's recovery phrase.",
            color = Pal.TextSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "Without the same 12 or 24 words, this wallet cannot open the file - not even to " +
                "tell you what is inside it.",
            color = Pal.Warning,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(10.dp))
        Text(
            "This wallet is on $currentNetwork. A backup of another chain is refused. If this " +
                "is a new phone, restore the recovery phrase first and come back to this " +
                "screen - the file then replaces the channel data the node started with.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
        Spacer(Modifier.height(16.dp))
        PrimaryButton(text = "Choose backup file", onClick = onChoose)
        if (error != null) {
            Spacer(Modifier.height(10.dp))
            Text(error, color = Pal.Danger, fontSize = 12.sp, lineHeight = 17.sp)
        }
    }
}

@Composable
private fun RestoreReview(
    review: BackupReview,
    nowEpochSecs: Long,
    acknowledged: Boolean,
    onAcknowledged: (Boolean) -> Unit,
    onContinue: () -> Unit,
    onCancel: () -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Grad.tile())
                .border(1.dp, Pal.Border, RoundedCornerShape(14.dp))
                .padding(14.dp)
        ) {
            LabelRow("Saved", backupSavedLabel(review.manifest.createdAtEpochSecs, nowEpochSecs))
            Spacer(Modifier.height(6.dp))
            LabelRow("Network", review.manifest.network)
            Spacer(Modifier.height(6.dp))
            LabelRow("Channels", review.manifest.channelCount.toString())
            Spacer(Modifier.height(6.dp))
            LabelRow(
                "Node",
                review.manifest.nodeId.takeIf { it.isNotBlank() }?.let { Fmt.shortId(it) } ?: "not named"
            )
        }

        if (review.problems.isNotEmpty()) {
            Spacer(Modifier.height(12.dp))
            review.problems.forEach { problem ->
                Text(problem, color = Pal.Danger, fontSize = 12.sp, lineHeight = 17.sp)
                Spacer(Modifier.height(6.dp))
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(
            "This app cannot know whether this file is the newest state of your channels. " +
                "One payment after it was saved is enough to make it out of date, and with an " +
                "out-of-date state you can lose the whole balance of that channel. Restore it " +
                "only if the phone it came from is lost or its data is gone.",
            color = Pal.Warning,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(10.dp))
        review.warnings.forEach { warning ->
            Text(warning, color = Pal.TextSecondary, fontSize = 12.sp, lineHeight = 17.sp)
            Spacer(Modifier.height(6.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "The channel data on this phone is replaced. The store that was here is kept " +
                "aside until the node starts from the restored one, and the node restarts.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )

        if (review.canRestore) {
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(
                    checked = acknowledged,
                    onCheckedChange = onAcknowledged,
                    colors = CheckboxDefaults.colors(
                        checkedColor = Pal.Accent,
                        uncheckedColor = Pal.TextSecondary,
                        checkmarkColor = Pal.OnAccent
                    )
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "I understand that I can lose the whole balance of a channel that changed " +
                        "since this file was saved, and that this app cannot tell if one did.",
                    color = Pal.TextPrimary,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            text = "Restore this backup",
            onClick = onContinue,
            enabled = review.canRestore && acknowledged
        )
        Spacer(Modifier.height(8.dp))
        GhostButton(text = "Cancel", onClick = onCancel, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun RestoreProgress(done: List<RestoreStep>, failedAt: RestoreStep?) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            "Restoring",
            color = Pal.TextPrimary,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )
        Spacer(Modifier.height(12.dp))
        RestoreStep.entries.forEachIndexed { index, step ->
            val state = when {
                done.contains(step) -> StepState.DONE
                failedAt == step -> StepState.FAILED
                failedAt == null && done.size == index -> StepState.ACTIVE
                else -> StepState.PENDING
            }
            StepRow(label = stepLabel(step), state = state)
            Spacer(Modifier.height(8.dp))
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "The node store on this phone is replaced by the backup's. The one that was here " +
                "is kept aside until the restored store starts.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
    }
}

@Composable
private fun RestoreResult(
    outcome: ChannelRestoreOutcome?,
    partialFailure: String?,
    error: String?,
    done: List<RestoreStep>,
    failedAt: RestoreStep?,
    onClose: () -> Unit
) {
    val restored = outcome
    Column(Modifier.fillMaxWidth()) {
        when {
            restored != null && restored.started -> {
                Text(
                    "Channel backup restored",
                    color = Pal.Positive,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Restored ${restored.manifest.channelCount} " +
                        (if (restored.manifest.channelCount == 1) "channel" else "channels") +
                        " from a ${restored.manifest.network} backup. The node restarted on it.",
                    color = Pal.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
            }

            restored != null -> {
                Text(
                    "Restored, but the node did not start",
                    color = Pal.Warning,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "Your channel data is in place: ${restored.manifest.channelCount} " +
                        (if (restored.manifest.channelCount == 1) "channel" else "channels") +
                        " from a ${restored.manifest.network} backup.",
                    color = Pal.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                if (partialFailure != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "The node could not start yet: $partialFailure",
                        color = Pal.TextSecondary,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "Start the node again when the connection is back. Restoring the file again " +
                        "is not needed.",
                    color = Pal.TextTertiary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }

            else -> {
                Text(
                    "The backup was not restored",
                    color = Pal.Danger,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    error ?: "This backup could not be restored.",
                    color = Pal.TextSecondary,
                    fontSize = 12.sp,
                    lineHeight = 17.sp
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    "The channel data that was on this phone was kept.",
                    color = Pal.TextTertiary,
                    fontSize = 11.sp,
                    lineHeight = 15.sp
                )
            }
        }

        if (done.isNotEmpty() || failedAt != null) {
            Spacer(Modifier.height(14.dp))
            RestoreStep.entries.forEach { step ->
                val state = when {
                    done.contains(step) -> StepState.DONE
                    failedAt == step -> StepState.FAILED
                    else -> StepState.PENDING
                }
                StepRow(label = stepLabel(step), state = state)
                Spacer(Modifier.height(6.dp))
            }
        }

        Spacer(Modifier.height(16.dp))
        PrimaryButton(text = "Done", onClick = onClose)
    }
}

@Composable
private fun StepRow(label: String, state: StepState) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(
                    when (state) {
                        StepState.DONE -> Pal.Positive
                        StepState.FAILED -> Pal.Danger
                        StepState.ACTIVE -> Pal.Accent
                        StepState.PENDING -> Pal.SurfaceElevated
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            when (state) {
                StepState.DONE -> Text("✓", color = Pal.OnAccent, fontSize = 11.sp)
                StepState.FAILED -> Text("×", color = Pal.OnAccent, fontSize = 12.sp)
                StepState.ACTIVE -> CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    color = Pal.OnAccent,
                    strokeWidth = 1.5.dp
                )
                StepState.PENDING -> Unit
            }
        }
        Spacer(Modifier.width(10.dp))
        Text(
            label,
            color = when (state) {
                StepState.DONE -> Pal.TextPrimary
                StepState.ACTIVE -> Pal.TextPrimary
                StepState.FAILED -> Pal.Danger
                StepState.PENDING -> Pal.TextTertiary
            },
            fontSize = 12.sp,
            lineHeight = 16.sp
        )
    }
}

/** The five steps of a restore, in the words the sheet uses for them. */
private fun stepLabel(step: RestoreStep): String = when (step) {
    RestoreStep.OPENED -> "Open the file with your recovery phrase"
    RestoreStep.READ -> "Read what the backup holds"
    RestoreStep.CHECKED -> "Check it belongs to this wallet"
    RestoreStep.REPLACED -> "Replace the node store (the previous one kept aside)"
    RestoreStep.STARTED -> "Start the node from the restored store"
}
