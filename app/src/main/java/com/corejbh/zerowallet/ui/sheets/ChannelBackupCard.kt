package com.corejbh.zerowallet.ui.sheets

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.corejbh.zerowallet.core.AutoBackupPolicy
import com.corejbh.zerowallet.core.ChannelBackupBadge
import com.corejbh.zerowallet.core.ChannelBackupReview
import com.corejbh.zerowallet.core.ChannelBackupStatus
import com.corejbh.zerowallet.core.Fmt
import com.corejbh.zerowallet.core.WalletState
import com.corejbh.zerowallet.ui.components.GhostButton
import com.corejbh.zerowallet.ui.components.PrimaryButton
import com.corejbh.zerowallet.ui.components.SegmentedOptions
import com.corejbh.zerowallet.ui.theme.Grad
import com.corejbh.zerowallet.ui.theme.Pal

/**
 * The channel backup card in Settings.
 *
 * One badge says where the wallet stands, one line says when the file was saved and what has
 * moved since, and the buttons below either make a new file, hand it to another app, replace
 * this phone's channel data with one, or prove that the file in the chosen folder really opens.
 *
 * Nothing here decides anything: [ChannelBackupStatus] works out the badge and the line, and
 * every action is a callback up to the sheet, which owns the busy flag and the authorization.
 * The encryption note is not decoration either - the card is where a user finds out that the
 * file is sealed with their phrase and that losing the phrase loses the file with it.
 */
@Composable
internal fun ChannelBackupCard(
    state: WalletState,
    nowEpochSecs: Long,
    busy: Boolean,
    statusText: String?,
    statusFailed: Boolean,
    onSaveNow: () -> Unit,
    onShare: () -> Unit,
    onRestore: () -> Unit,
    onTest: () -> Unit,
    onChooseFolder: () -> Unit,
    onAutoEnabled: (Boolean) -> Unit,
    onInterval: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val status = ChannelBackupStatus.of(state, nowEpochSecs)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Grad.glass())
            .border(1.dp, Pal.Border, RoundedCornerShape(16.dp))
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BackupBadge(status.badge)
            Spacer(Modifier.width(10.dp))
            Text(
                if (status.hasBackup) "Sealed with your recovery phrase" else "Nothing saved yet",
                color = Pal.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            status.detail,
            color = if (status.badge == ChannelBackupBadge.LAST_BACKUP_FAILED) Pal.Danger else Pal.TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 17.sp
        )
        Spacer(Modifier.height(8.dp))
        Text(
            "AES-256-GCM, key from your 12 or 24 words (PBKDF2-HMAC-SHA256, 210,000 rounds, " +
                "a random salt per file). Without the words this file is random bytes.",
            color = Pal.TextTertiary,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
        Spacer(Modifier.height(8.dp))
        Text(
            status.hashShort?.let { "SHA-256 $it" } ?: "Hash not recorded for this file",
            color = Pal.TextSecondary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )

        Spacer(Modifier.height(14.dp))
        Box(Modifier.fillMaxWidth().height(1.dp).background(Pal.Border))
        Spacer(Modifier.height(14.dp))

        AutoBackupBlock(
            state = state,
            nowEpochSecs = nowEpochSecs,
            onAutoEnabled = onAutoEnabled,
            onInterval = onInterval,
            onChooseFolder = onChooseFolder
        )

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            text = if (busy) "Working" else "SAVE BACKUP NOW",
            onClick = onSaveNow,
            enabled = !busy && state.seedPresent,
            loading = busy
        )
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GhostButton(
                text = "Share backup",
                onClick = onShare,
                modifier = Modifier.weight(1f),
                enabled = !busy && state.seedPresent
            )
            GhostButton(
                text = "Restore",
                onClick = onRestore,
                modifier = Modifier.weight(1f),
                enabled = !busy && state.seedPresent
            )
        }
        Spacer(Modifier.height(8.dp))
        GhostButton(
            text = "Test backup",
            onClick = onTest,
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy && state.seedPresent
        )

        if (statusText != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                statusText,
                color = if (statusFailed) Pal.Danger else Pal.Positive,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }

        if (state.channels.isNotEmpty() || status.hasBackup) {
            Spacer(Modifier.height(10.dp))
            Text(
                "A backup only knows the channel states it saw. Every payment after it makes " +
                    "the file older than the channel. Restoring an old one can cost the whole " +
                    "balance of a channel that moved, so save a new one after each payment you " +
                    "would not want to lose, and restore only when this phone's data is gone.",
                color = Pal.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
    }
}

/** The one word for the wallet's backup state, in the palette it already has. */
@Composable
private fun BackupBadge(badge: ChannelBackupBadge) {
    val tone: Color = when (badge) {
        ChannelBackupBadge.BACKED_UP -> Pal.Positive
        ChannelBackupBadge.BACKUP_DUE -> Pal.Warning
        ChannelBackupBadge.NO_CHANNEL_BACKUP -> Pal.Warning
        ChannelBackupBadge.LAST_BACKUP_FAILED -> Pal.Danger
        ChannelBackupBadge.RESTORED_FROM_OLD_FORMAT -> Pal.Warning
        ChannelBackupBadge.NO_CHANNELS_YET -> Pal.TextTertiary
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(7.dp))
            .background(Pal.SurfaceElevated)
            .border(1.dp, tone.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Text(
            badge.label,
            color = tone,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp
        )
    }
}

/**
 * Automatic saves: the switch, the folder, how often, and the sentence that says what this
 * actually is - a save that only happens while the app is open.
 */
@Composable
internal fun AutoBackupBlock(
    state: WalletState,
    nowEpochSecs: Long,
    onAutoEnabled: (Boolean) -> Unit,
    onInterval: (Int) -> Unit,
    onChooseFolder: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                "Auto backup",
                color = Pal.TextPrimary,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(Modifier.height(3.dp))
            Text(
                state.autoBackupFolderLabel?.let { "Folder: $it" } ?: "No folder chosen",
                color = if (state.autoBackupFolderLabel == null) Pal.Warning else Pal.TextTertiary,
                fontSize = 11.sp,
                lineHeight = 15.sp
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = state.autoBackupEnabled,
            onCheckedChange = onAutoEnabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Pal.OnAccent,
                checkedTrackColor = Pal.Accent,
                uncheckedThumbColor = Pal.TextSecondary,
                uncheckedTrackColor = Pal.SurfaceElevated,
                uncheckedBorderColor = Pal.Border
            )
        )
    }
    Spacer(Modifier.height(8.dp))
    GhostButton(
        text = if (state.autoBackupFolderLabel == null) "Choose folder" else "Change folder",
        onClick = onChooseFolder,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(10.dp))
    val intervals = AutoBackupPolicy.INTERVALS_MINUTES
    Text(
        "AT MOST ONCE PER",
        color = Pal.TextSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.6.sp
    )
    Spacer(Modifier.height(6.dp))
    SegmentedOptions(
        options = intervals.map { AutoBackupPolicy.intervalLabel(it) },
        selected = intervals.indexOf(
            AutoBackupPolicy.normalizeInterval(state.autoBackupMinIntervalMinutes)
        ).coerceAtLeast(0),
        onSelect = { index -> onInterval(intervals[index]) }
    )
    Spacer(Modifier.height(8.dp))
    Text(
        "Auto saves run while the wallet is open — this wallet keeps no background service.",
        color = Pal.TextTertiary,
        fontSize = 11.sp,
        lineHeight = 15.sp
    )
    val lastAuto = state.lastAutoBackupEpochSecs
    if (lastAuto != null) {
        Spacer(Modifier.height(4.dp))
        Text(
            "Last automatic save: " +
                (ChannelBackupReview.ageLabel(lastAuto, nowEpochSecs) ?: "just now"),
            color = Pal.TextTertiary,
            fontSize = 11.sp
        )
    }
    if (state.autoBackupWaitingForUnlock) {
        Spacer(Modifier.height(4.dp))
        Text(
            "A save is waiting for the wallet to be unlocked.",
            color = Pal.Warning,
            fontSize = 11.sp,
            lineHeight = 15.sp
        )
    }
    val error = state.lastBackupError
    if (state.lastBackupFailed && error != null) {
        Spacer(Modifier.height(4.dp))
        Text(error, color = Pal.Danger, fontSize = 11.sp, lineHeight = 15.sp)
    }
}

/** A small tappable line for the home screen, used when a backup is due or failed. */
@Composable
internal fun BackupStrip(text: String, onBackUp: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Grad.tile())
            .border(1.dp, Pal.Warning.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .clickable(onClick = onBackUp)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = Pal.Warning, fontSize = 12.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(
            "BACK UP",
            color = Pal.AccentBright,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.6.sp
        )
    }
}

/** The saved time of a backup as the restore sheet shows it, with its age. */
internal fun backupSavedLabel(savedAtEpochSecs: Long, nowEpochSecs: Long): String {
    if (savedAtEpochSecs <= 0L) return "date not recorded"
    val age = ChannelBackupReview.ageLabel(savedAtEpochSecs, nowEpochSecs)
    return Fmt.dateTime(savedAtEpochSecs) + if (age != null) " ($age)" else ""
}
