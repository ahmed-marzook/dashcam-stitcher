package com.dashcam.stitcher

import android.app.Activity
import android.app.RecoverableSecurityException
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private data class HistoryItem(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val dateAddedSeconds: Long,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(onClose: () -> Unit) {
    BackHandler(onBack = onClose)

    val context = LocalContext.current
    val resolver = context.contentResolver
    val scope = rememberCoroutineScope()

    var videos by remember { mutableStateOf<List<HistoryItem>?>(null) }
    var reloadKey by remember { mutableIntStateOf(0) }
    // API 29 only: confirmation dialog target, and the item to retry after the user grants access.
    var confirmDelete by remember { mutableStateOf<HistoryItem?>(null) }
    var retryDeleteUri by remember { mutableStateOf<Uri?>(null) }

    LaunchedEffect(reloadKey) {
        videos = withContext(Dispatchers.IO) { querySavedVideos(resolver) }
    }

    val deleteLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        val retry = retryDeleteUri
        retryDeleteUri = null
        if (result.resultCode == Activity.RESULT_OK) {
            if (retry != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                // API 29: access was granted, now actually delete it.
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { resolver.delete(retry, null, null) }
                    }
                    reloadKey++
                }
            } else {
                reloadKey++
            }
        }
    }

    fun requestDelete(video: HistoryItem) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val pi = MediaStore.createTrashRequest(resolver, listOf(video.uri), true)
                deleteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
            } catch (e: Exception) {
                Toast.makeText(context, "Couldn't delete: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            confirmDelete = video
        }
    }

    fun deleteOnQ(video: HistoryItem) {
        scope.launch {
            val needsPermission: RecoverableSecurityException? = withContext(Dispatchers.IO) {
                try {
                    resolver.delete(video.uri, null, null)
                    null
                } catch (e: RecoverableSecurityException) {
                    e
                } catch (e: Exception) {
                    null
                }
            }
            if (needsPermission != null) {
                retryDeleteUri = video.uri
                deleteLauncher.launch(
                    IntentSenderRequest.Builder(needsPermission.userAction.actionIntent.intentSender).build()
                )
            } else {
                reloadKey++
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Saved videos") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.Default.Close, contentDescription = "Close")
                    }
                },
            )
        }
    ) { padding ->
        val list = videos
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            when {
                list == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                list.isEmpty() -> Text(
                    "No saved videos yet. Videos you make appear here.",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(32.dp),
                )
                else -> LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    item(key = "header") {
                        val total = list.sumOf { it.sizeBytes }
                        val noun = if (list.size == 1) "video" else "videos"
                        Text(
                            "${list.size} $noun · ${formatSize(total)} on this phone",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(list, key = { it.uri.toString() }) { video ->
                        SavedVideoRow(
                            video = video,
                            resolver = resolver,
                            onPlay = { playVideo(context, video.uri) },
                            onShare = { shareVideo(context, video.uri) },
                            onDelete = { requestDelete(video) },
                        )
                    }
                }
            }
        }
    }

    confirmDelete?.let { video ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete video?") },
            text = { Text("Delete ${shortName(video.displayName)}? This can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    deleteOnQ(video)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun SavedVideoRow(
    video: HistoryItem,
    resolver: ContentResolver,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onDelete: () -> Unit,
) {
    val thumb by produceState<Bitmap?>(initialValue = null, video.uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { resolver.loadThumbnail(video.uri, Size(320, 180), null) }.getOrNull()
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Row(
            Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val thumbModifier = Modifier
                .width(112.dp)
                .height(63.dp)
                .clip(RoundedCornerShape(8.dp))
            val bmp = thumb
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = thumbModifier,
                )
            } else {
                Box(thumbModifier.background(Color.Gray.copy(alpha = 0.35f)))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    shortName(video.displayName),
                    style = MaterialTheme.typography.bodyLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${formatSize(video.sizeBytes)} · ${formatDate(video.dateAddedSeconds)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row {
                    IconButton(onClick = onPlay) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Play")
                    }
                    IconButton(onClick = onShare) {
                        Icon(Icons.Default.Share, contentDescription = "Share")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete")
                    }
                }
            }
        }
    }
}

private fun querySavedVideos(resolver: ContentResolver): List<HistoryItem> {
    val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    val projection = arrayOf(
        MediaStore.Video.Media._ID,
        MediaStore.Video.Media.DISPLAY_NAME,
        MediaStore.Video.Media.SIZE,
        MediaStore.Video.Media.DATE_ADDED,
    )
    val selection = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ?"
    val args = arrayOf("Movies/Dashcam%")
    val order = "${MediaStore.Video.Media.DATE_ADDED} DESC"
    val out = mutableListOf<HistoryItem>()
    try {
        resolver.query(collection, projection, selection, args, order)?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val dateCol = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                out += HistoryItem(
                    uri = ContentUris.withAppendedId(collection, id),
                    displayName = c.getString(nameCol) ?: "Video $id",
                    sizeBytes = c.getLong(sizeCol),
                    dateAddedSeconds = c.getLong(dateCol),
                )
            }
        }
    } catch (e: Exception) {
        // Leave the list empty if the query fails.
    }
    return out
}

private fun shortName(displayName: String): String =
    displayName.removePrefix("Dashcam ").let {
        if (it.endsWith(".mp4", ignoreCase = true)) it.dropLast(4) else it
    }

private fun formatSize(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return when {
        mb >= 1024.0 -> String.format(Locale.getDefault(), "%.1f GB", mb / 1024.0)
        mb >= 1.0 -> String.format(Locale.getDefault(), "%.0f MB", mb)
        else -> String.format(Locale.getDefault(), "%.0f KB", bytes / 1024.0)
    }
}

private fun formatDate(epochSeconds: Long): String =
    SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault()).format(Date(epochSeconds * 1000L))

private fun playVideo(context: Context, uri: Uri) {
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "video/mp4")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app found to play videos", Toast.LENGTH_SHORT).show()
    }
}

private fun shareVideo(context: Context, uri: Uri) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "video/mp4"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(Intent.createChooser(send, "Share video"))
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "No app found to share with", Toast.LENGTH_SHORT).show()
    }
}
