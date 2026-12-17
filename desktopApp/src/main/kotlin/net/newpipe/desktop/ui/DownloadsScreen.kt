/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import net.newpipe.desktop.download.Download
import net.newpipe.desktop.download.DownloadState
import net.newpipe.desktop.extract.userMessage
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_close
import newpipe.desktopapp.generated.resources.ic_folder
import newpipe.desktopapp.generated.resources.ic_refresh

@Composable
fun DownloadsScreen() {
    val app = LocalApp.current
    val all by app.downloads.downloads.collectAsState()
    val downloads = all.sortedByDescending { it.state is DownloadState.Failed } // Keeps the order otherwise
    val scroll = rememberLazyListState()
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            Modifier.fillMaxSize(),
            scroll,
            GRID_PADDING,
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            item("header") {
                Header("Downloads") {
                    if (downloads.any { it.isActive }) {
                        OutlinedButton(app.downloads::stopAll) { Text("Stop all") }
                    }
                    if (downloads.any { !it.isActive }) {
                        OutlinedButton(app.downloads::removeFinished) { Text("Clear finished") }
                    }
                    Button({ app.openDownloadFolder() }) { Text("Open folder") }
                }
            }
            if (downloads.isEmpty()) {
                item("empty") {
                    CenterMessage(
                        "Nothing downloaded yet. Use “Download as music” in the menu of any video, " +
                            "or “Download all” in a playlist.",
                        Modifier.heightIn(min = 300.dp)
                    )
                }
            }
            if (downloads.any { it.state is DownloadState.Failed }) item("help") { FailureHelp() }
            items(downloads.size, { downloads[it].id }) { DownloadRow(downloads[it]) }
        }
        VerticalScrollbar(
            rememberScrollbarAdapter(scroll),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp)
        )
    }
}

@Composable
private fun FailureHelp() {
    val app = LocalApp.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically
    ) {
        Text(
            "If many downloads fail, the website has probably changed. A new version of yt-dlp often helps.",
            Modifier.weight(1f),
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        OutlinedButton({ app.navigator.openRoot(Screen.Settings) }) { Text("Settings") }
    }
}

private fun Download.text(): String = when (state) {
    DownloadState.Waiting -> "Waiting"

    is DownloadState.Running -> listOfNotNull(
        if (state.progress == null) "Starting" else "${(state.progress * 100).toInt()} %",
        state.bytesPerSecond?.let { "%.1f MB/s".format(Locale.ROOT, it / 1e6) }
    ).joinToString(" · ")

    DownloadState.Finishing -> "Adding title, artist and cover"

    is DownloadState.Done -> {
        val file = if (state.file.startsWith(root)) root.relativize(state.file) else state.file
        if (state.existed) "You already have this song: $file" else "$file"
    }

    is DownloadState.Failed -> state.message
}

@Composable
private fun DownloadRow(download: Download) {
    val app = LocalApp.current
    val state = download.state
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable {
            if (state is DownloadState.Done) app.openFile(state.file) else app.watch(download.video)
        }.padding(6.dp),
        Arrangement.spacedBy(12.dp),
        Alignment.CenterVertically
    ) {
        VideoThumbnail(download.video, Modifier.width(104.dp))
        Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(
                download.video.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val progress = (state as? DownloadState.Running)?.progress
            when {
                progress != null -> LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())

                state is DownloadState.Running || state == DownloadState.Finishing ->
                    LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            Text(
                download.text(),
                style = MaterialTheme.typography.bodySmall,
                color = if (state is DownloadState.Failed) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        when (state) {
            is DownloadState.Done ->
                IconAction(Res.drawable.ic_folder, "Show in folder") { app.showInFolder(state.file) }

            is DownloadState.Failed ->
                IconAction(Res.drawable.ic_refresh, "Try again") { app.downloads.retry(download.id) }

            else -> Unit
        }
        IconAction(Res.drawable.ic_close, if (download.isActive) "Stop" else "Remove from list") {
            app.downloads.remove(download.id)
        }
    }
}

private const val INSTALL_FFMPEG = "winget install Gyan.FFmpeg"

/** Shown before the first download, if something is missing for it. */
@Composable
fun DownloadSetupDialog(request: MusicRequest) {
    val app = LocalApp.current
    val close = { app.waitingForSetup = null }
    if (app.ytDlp.ffmpeg == null) {
        AlertDialog(
            onDismissRequest = close,
            title = { Text("FFmpeg is missing") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "NewPipe needs the free program FFmpeg to write the title, artist and cover into " +
                            "your songs. Install it with this command, then start NewPipe again:"
                    )
                    SelectionContainer { Text(INSTALL_FFMPEG, fontFamily = FontFamily.Monospace) }
                }
            },
            confirmButton = { Button({ app.copy(INSTALL_FFMPEG) }) { Text("Copy command") } },
            dismissButton = { TextButton(close) { Text("Close") } }
        )
        return
    }
    val setup = remember { YtDlpUpdate(app) }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Set up downloads") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Downloads use yt-dlp, the free program that the Android app Seal is built around. " +
                        "NewPipe fetches it once from github.com/yt-dlp (about 24 MB)."
                )
                setup.progress?.let { progress -> LinearProgressIndicator({ progress }, Modifier.fillMaxWidth()) }
                setup.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button(
                {
                    setup.start {
                        close()
                        app.download(request)
                    }
                },
                enabled = setup.progress == null
            ) { Text("Download yt-dlp") }
        },
        dismissButton = {
            TextButton({
                setup.cancel()
                close()
            }) { Text("Cancel") }
        }
    )
}

/** Fetches yt-dlp, for the dialog and for the settings. */
class YtDlpUpdate(private val app: AppState) {
    var progress by mutableStateOf<Float?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    /** @param onSuccess gets whether there was a new version */
    fun start(onSuccess: (Boolean) -> Unit) {
        if (progress != null) return
        progress = 0f
        error = null
        job = app.scope.launch {
            try {
                val new = app.ytDlp.update { progress = it }
                progress = null
                onSuccess(new)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.userMessage()
            } finally {
                progress = null
            }
        }
    }

    fun cancel() = job?.cancel()
}
