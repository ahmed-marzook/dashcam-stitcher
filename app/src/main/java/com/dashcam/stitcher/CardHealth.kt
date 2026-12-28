package com.dashcam.stitcher

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Result of [CardScanner.health]. Null capacity/free means the phone couldn't tell us. */
data class CardHealth(
    val capacityBytes: Long?,
    val freeBytes: Long?,
    val lostDirFiles: Int,
    val incompleteClips: Int,
    val tinyClips: Int,
    val unreadableFolders: Int,
) {
    /** Plain-English list of what looks wrong; empty when the card looks fine. */
    val problems: List<String>
        get() = buildList {
            if (lostDirFiles > 0) add(
                "$lostDirFiles recovered ${plural(lostDirFiles, "fragment", "fragments")} in LOST.DIR – a sign of file system errors"
            )
            if (incompleteClips > 0) add(
                "$incompleteClips ${plural(incompleteClips, "clip is", "clips are")} missing a camera"
            )
            if (tinyClips > 0) add(
                "$tinyClips ${plural(tinyClips, "clip is", "clips are")} unusually small (possibly damaged)"
            )
            if (unreadableFolders > 0) add(
                "$unreadableFolders clip ${plural(unreadableFolders, "folder", "folders")} couldn't be read"
            )
        }

    val needsAttention: Boolean
        get() = lostDirFiles > 0 || incompleteClips > 0 || tinyClips > 0 || unreadableFolders > 0

    /** e.g. "28.8 GB card · 10.0 GB free", or null if nothing is known. */
    val capacityLine: String?
        get() = when {
            capacityBytes != null && freeBytes != null -> "${gb(capacityBytes)} card · ${gb(freeBytes)} free"
            capacityBytes != null -> "${gb(capacityBytes)} card"
            freeBytes != null -> "${gb(freeBytes)} free"
            else -> null
        }

    private companion object {
        fun plural(n: Int, one: String, many: String) = if (n == 1) one else many
        fun gb(bytes: Long) = String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)
    }
}

@Composable
fun CardHealthCard(health: CardHealth, modifier: Modifier = Modifier) {
    val bad = health.needsAttention
    val statusColor = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary
    Card(modifier = modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (bad) Icons.Default.Warning else Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = statusColor,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "Card health",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    if (bad) "Needs attention" else "Looks good",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = statusColor,
                )
            }
            health.capacityLine?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            for (p in health.problems) {
                Text("• $p", style = MaterialTheme.typography.bodyMedium)
            }
            if (bad) {
                Text(
                    "Save any trips you want to keep, then format the card in the dashcam's own settings menu. " +
                        "Formatting in the dashcam every month keeps the card healthy.",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                Text(
                    "Tip: format the card in the dashcam about once a month.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}
