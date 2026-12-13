// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.DateFormat
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Collections
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.idroid.panel.ui.theme.IdroidAccent
import dev.idroid.panel.ui.theme.IdroidBg
import dev.idroid.panel.ui.theme.IdroidCard
import dev.idroid.panel.ui.theme.IdroidCardElevated
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import dev.idroid.panel.ui.theme.IdroidTextSecondary
import dev.idroid.panel.ui.theme.IdroidTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Date

/**
 * Offline gallery and file transfer hub between Android and the active guest (iOS/iPadOS/macOS).
 */
class GuestShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            IdroidTheme {
                GuestShareScreen(onBack = { finish() })
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun GuestShareScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = context as? ComponentActivity
    val scope = rememberCoroutineScope()
    val device = remember { Device.current(context) }

    var allItems by remember { mutableStateOf<List<GuestShare.Item>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var category by remember { mutableStateOf(GuestShare.Category.ALL) }
    val selectedKeys = remember { mutableStateListOf<String>() }
    var linkedFolders by remember { mutableStateOf(GuestShare.linkedFolders(context)) }
    var refreshTrigger by remember { mutableIntStateOf(0) }

    var activeItemDialog by remember { mutableStateOf<GuestShare.Item?>(null) }
    var showFolderActions by remember { mutableStateOf(false) }
    var pendingSaveAsItem by remember { mutableStateOf<GuestShare.Item?>(null) }

    val thumbCache = remember {
        object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 1024L / 8L).toInt().coerceAtLeast(4096)) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
        }
    }

    LaunchedEffect(refreshTrigger) {
        scanning = true
        val loaded = withContext(Dispatchers.IO) { GuestShare.listGuestItems(context, device) }
        allItems = loaded
        selectedKeys.retainAll(loaded.map { it.file.path }.toSet())
        scanning = false
    }

    val filteredItems = remember(allItems, category) {
        when (category) {
            GuestShare.Category.ALL -> allItems
            GuestShare.Category.MEDIA -> allItems.filter { it.isMedia }
            GuestShare.Category.FILES -> allItems.filter { !it.isMedia }
        }
    }

    fun sendToGuest(uris: List<Uri>) {
        if (uris.isEmpty()) return
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { GuestShare.sendToGuest(context, device, uris) }
                val msg = if (res.mediaQueued > 0) {
                    context.getString(R.string.share_sent_to_ios, res.totalSaved, res.mediaQueued)
                } else {
                    context.getString(R.string.share_sent_to_ios_files, res.totalSaved)
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                refreshTrigger++
            } catch (e: Exception) {
                Toast.makeText(context, context.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    fun syncLinkedNow() {
        scope.launch {
            try {
                val res = withContext(Dispatchers.IO) { GuestShare.syncLinkedFolders(context, device) }
                val msg = if (res.totalSaved > 0) {
                    context.getString(R.string.share_folder_synced, res.totalSaved, device.deviceName)
                } else {
                    context.getString(R.string.share_folder_up_to_date)
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                refreshTrigger++
            } catch (e: Exception) {
                Toast.makeText(context, context.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        sendToGuest(uris)
    }
    val filesPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        sendToGuest(uris)
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && GuestShare.addLinkedFolder(context, uri)) {
            linkedFolders = GuestShare.linkedFolders(context)
            syncLinkedNow()
        }
    }
    val saveAsPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { dst ->
        val item = pendingSaveAsItem
        pendingSaveAsItem = null
        if (dst != null && item != null) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { GuestShare.saveToUri(context, item, dst) }
                    Toast.makeText(context, context.getString(R.string.share_saved_to_android, item.name), Toast.LENGTH_SHORT).show()
                } catch (e: IOException) {
                    Toast.makeText(context, context.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun saveItemsToDevice(items: List<GuestShare.Item>) {
        if (items.isEmpty()) return
        if (Build.VERSION.SDK_INT < 29) {
            pendingSaveAsItem = items.first()
            saveAsPicker.launch(items.first().name)
            return
        }
        scope.launch {
            try {
                var saved = 0
                withContext(Dispatchers.IO) {
                    for (item in items) {
                        if (GuestShare.saveToAndroidMediaStore(context, item) != null) saved++
                    }
                }
                val label = if (items.size == 1) items[0].name else "$saved items"
                Toast.makeText(context, context.getString(R.string.share_saved_to_android, label), Toast.LENGTH_SHORT).show()
                selectedKeys.clear()
            } catch (e: IOException) {
                Toast.makeText(context, context.getString(R.string.share_failed, e.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    Scaffold(
        containerColor = IdroidBg,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = IdroidBg,
                    titleContentColor = IdroidTextPrimary
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("share_back_button")
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = IdroidTextPrimary
                        )
                    }
                },
                title = {
                    Column {
                        Text(stringResource(R.string.share_title), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            text = device.deviceName,
                            style = MaterialTheme.typography.labelMedium,
                            color = IdroidTextSecondary
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = { refreshTrigger++ },
                        modifier = Modifier.testTag("share_refresh_button")
                    ) {
                        Icon(
                            Icons.Filled.Refresh,
                            contentDescription = stringResource(R.string.retry),
                            tint = IdroidTextPrimary
                        )
                    }
                }
            )
        }
    ) { padding ->
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 156.dp),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Button(
                            onClick = {
                                mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                            },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("share_send_media_button")
                        ) {
                            Icon(Icons.Filled.PhotoLibrary, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = device.wordsString(stringResource(R.string.share_send_media)),
                                maxLines = 2
                            )
                        }
                        OutlinedButton(
                            onClick = { filesPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("share_send_files_button")
                        ) {
                            Icon(Icons.Filled.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = device.wordsString(stringResource(R.string.share_send_files)),
                                maxLines = 2
                            )
                        }
                    }

                    Card(
                        colors = CardDefaults.cardColors(containerColor = IdroidCard),
                        onClick = {
                            if (linkedFolders.isEmpty()) folderPicker.launch(null)
                            else showFolderActions = true
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("share_linked_folder_card")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(14.dp)
                        ) {
                            Icon(
                                Icons.Filled.Collections,
                                contentDescription = stringResource(R.string.share_connect_folder),
                                tint = IdroidAccent
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.share_connect_folder),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = IdroidTextPrimary
                                )
                                val subtitle = if (linkedFolders.isEmpty()) {
                                    stringResource(R.string.share_connect_folder_detail, device.system)
                                } else {
                                    stringResource(
                                        R.string.share_folder_connected,
                                        linkedFolders.joinToString(", ") { GuestShare.folderLabel(it) }
                                    )
                                }
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = IdroidTextSecondary
                                )
                            }
                        }
                    }

                    Text(
                        text = stringResource(R.string.share_from_guest_heading, device.deviceName),
                        style = MaterialTheme.typography.labelLarge,
                        color = IdroidAccent
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = category == GuestShare.Category.ALL,
                            onClick = { category = GuestShare.Category.ALL },
                            label = { Text(stringResource(R.string.share_filter_all)) },
                            modifier = Modifier.testTag("share_filter_all")
                        )
                        FilterChip(
                            selected = category == GuestShare.Category.MEDIA,
                            onClick = { category = GuestShare.Category.MEDIA },
                            label = { Text(stringResource(R.string.share_filter_media)) },
                            modifier = Modifier.testTag("share_filter_media")
                        )
                        FilterChip(
                            selected = category == GuestShare.Category.FILES,
                            onClick = { category = GuestShare.Category.FILES },
                            label = { Text(stringResource(R.string.share_filter_files)) },
                            modifier = Modifier.testTag("share_filter_files")
                        )
                    }

                    if (selectedKeys.isNotEmpty()) {
                        Surface(
                            color = IdroidCardElevated,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = stringResource(R.string.share_selected_count, selectedKeys.size),
                                    style = MaterialTheme.typography.titleSmall,
                                    color = IdroidTextPrimary,
                                    modifier = Modifier.weight(1f)
                                )
                                val selectedItems = allItems.filter { selectedKeys.contains(it.file.path) }
                                TextButton(
                                    onClick = { saveItemsToDevice(selectedItems) },
                                    modifier = Modifier.testTag("share_save_selected_button")
                                ) {
                                    Text(stringResource(R.string.share_save_device))
                                }
                                TextButton(
                                    onClick = {
                                        if (activity != null) GuestShare.shareOffline(activity, selectedItems)
                                    },
                                    modifier = Modifier.testTag("share_send_selected_button")
                                ) {
                                    Text(stringResource(R.string.share_offline_send))
                                }
                                TextButton(
                                    onClick = { selectedKeys.clear() },
                                    modifier = Modifier.testTag("share_clear_selection_button")
                                ) {
                                    Text(stringResource(R.string.share_clear_selection))
                                }
                            }
                        }
                    }
                }
            }

            if (scanning) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 36.dp)
                    ) {
                        CircularProgressIndicator(color = IdroidAccent)
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = stringResource(R.string.share_scanning, device.deviceName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = IdroidTextSecondary
                        )
                    }
                }
            } else if (filteredItems.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = IdroidCard),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(R.string.share_empty, device.deviceName, device.kind),
                            style = MaterialTheme.typography.bodyMedium,
                            color = IdroidTextSecondary,
                            modifier = Modifier.padding(18.dp)
                        )
                    }
                }
            } else {
                items(filteredItems, key = { it.file.path }) { item ->
                    val isSelected = selectedKeys.contains(item.file.path)
                    GuestItemCard(
                        item = item,
                        selected = isSelected,
                        thumbCache = thumbCache,
                        onClick = {
                            if (selectedKeys.isNotEmpty()) {
                                if (isSelected) selectedKeys.remove(item.file.path)
                                else selectedKeys.add(item.file.path)
                            } else {
                                activeItemDialog = item
                            }
                        },
                        onLongClick = {
                            if (isSelected) selectedKeys.remove(item.file.path)
                            else selectedKeys.add(item.file.path)
                        }
                    )
                }
            }
        }
    }

    activeItemDialog?.let { item ->
        AlertDialog(
            onDismissRequest = { activeItemDialog = null },
            title = { Text(item.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                val dateText = DateFormat.getMediumDateFormat(context).format(Date(item.modified))
                Text("${item.sourceLabel} · ${Setup.bytes(item.size)} · $dateText")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        activeItemDialog = null
                        saveItemsToDevice(listOf(item))
                    },
                    modifier = Modifier.testTag("share_item_save_button")
                ) {
                    Text(stringResource(R.string.share_save_device))
                }
            },
            dismissButton = {
                Row {
                    TextButton(
                        onClick = {
                            activeItemDialog = null
                            pendingSaveAsItem = item
                            saveAsPicker.launch(item.name)
                        },
                        modifier = Modifier.testTag("share_item_save_as_button")
                    ) {
                        Text(stringResource(R.string.share_save_as))
                    }
                    TextButton(
                        onClick = {
                            activeItemDialog = null
                            if (activity != null) GuestShare.shareOffline(activity, listOf(item))
                        },
                        modifier = Modifier.testTag("share_item_share_button")
                    ) {
                        Text(stringResource(R.string.share_offline_send))
                    }
                }
            }
        )
    }

    if (showFolderActions) {
        AlertDialog(
            onDismissRequest = { showFolderActions = false },
            title = { Text(stringResource(R.string.share_folder_actions_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            showFolderActions = false
                            syncLinkedNow()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("share_folder_sync_now_button")
                    ) {
                        Text(stringResource(R.string.share_folder_sync_now))
                    }
                    OutlinedButton(
                        onClick = {
                            showFolderActions = false
                            folderPicker.launch(null)
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("share_folder_change_button")
                    ) {
                        Text(stringResource(R.string.share_folder_change))
                    }
                    TextButton(
                        onClick = {
                            showFolderActions = false
                            GuestShare.clearLinkedFolders(context)
                            linkedFolders = emptyList()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("share_folder_disconnect_button")
                    ) {
                        Text(stringResource(R.string.share_folder_disconnect))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showFolderActions = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GuestItemCard(
    item: GuestShare.Item,
    selected: Boolean,
    thumbCache: LruCache<String, Bitmap>,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val key = item.file.path
    var bitmap by remember(key) { mutableStateOf(thumbCache.get(key)) }

    LaunchedEffect(key) {
        if (item.isMedia && bitmap == null) {
            val decoded = withContext(Dispatchers.IO) { GuestShare.loadThumbnail(item, 360) }
            if (decoded != null) {
                thumbCache.put(key, decoded)
                bitmap = decoded
            }
        }
    }

    val shape = RoundedCornerShape(14.dp)
    Card(
        shape = shape,
        colors = CardDefaults.cardColors(containerColor = if (selected) Color(0xFF1F3B2C) else IdroidCard),
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (selected) Modifier.border(2.dp, IdroidAccent, shape)
                else Modifier
            )
            .clip(shape)
            .combinedClickable(onClick = onClick, onLongClick = onLongClick)
            .testTag("guest_share_item_card")
    ) {
        Column {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1.1f)
                    .background(IdroidCardElevated)
            ) {
                val bmp = bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = item.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = if (item.isVideo) Icons.Filled.VideoFile else Icons.Filled.Description,
                        contentDescription = item.name,
                        tint = IdroidTextSecondary,
                        modifier = Modifier.size(40.dp)
                    )
                }
                if (selected) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = IdroidAccent,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .background(Color.Black.copy(alpha = 0.6f), CircleShape)
                    )
                }
            }
            Column(modifier = Modifier.padding(10.dp)) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    color = IdroidTextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = "${item.sourceLabel} · ${Setup.bytes(item.size)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = IdroidTextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
