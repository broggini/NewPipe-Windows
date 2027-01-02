/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package net.newpipe.desktop.ui

import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.russhwolf.settings.Settings
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Window
import java.nio.file.Path
import java.time.LocalDate
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.UIManager
import kotlin.reflect.KMutableProperty0
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import net.newpipe.app.preferences.AppearancePreferences
import net.newpipe.desktop.download.AudioFormat
import net.newpipe.desktop.extract.Extraction
import net.newpipe.desktop.sync.SyncStatus
import net.newpipe.sync.UnknownCertificateException
import newpipe.desktopapp.generated.resources.Res
import newpipe.desktopapp.generated.resources.ic_arrow_drop_down
import org.koin.compose.koinInject

@Composable
fun SettingsScreen() {
    val scroll = rememberScrollState()
    Box(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().verticalScroll(scroll).padding(24.dp),
            Arrangement.spacedBy(16.dp),
            Alignment.CenterHorizontally
        ) {
            ProfileSection()
            BackupSection()
            AppearanceSection()
            PlaybackSection()
            DownloadSection()
            ContentSection()
            AboutSection()
        }
        VerticalScrollbar(
            rememberScrollbarAdapter(scroll),
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(4.dp)
        )
    }
}

// region Building blocks

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) = Surface(
    Modifier.widthIn(max = 760.dp).fillMaxWidth(),
    MaterialTheme.shapes.large,
    MaterialTheme.colorScheme.surfaceContainer
) {
    Column(Modifier.padding(20.dp), Arrangement.spacedBy(12.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        content()
    }
}

@Composable
private fun Hint(text: String) = Text(
    text,
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant
)

@Composable
private fun SettingRow(title: String, summary: String?, modifier: Modifier = Modifier, control: @Composable () -> Unit) =
    Row(
        modifier.fillMaxWidth().padding(vertical = 4.dp),
        Arrangement.spacedBy(16.dp),
        Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (summary != null) Hint(summary)
        }
        control()
    }

@Composable
private fun SwitchSetting(title: String, summary: String?, property: KMutableProperty0<Boolean>) {
    var checked by remember { mutableStateOf(property.get()) }
    val change = { value: Boolean ->
        checked = value
        property.set(value)
    }
    SettingRow(title, summary, Modifier.clickable { change(!checked) }) { Switch(checked, change) }
}

@Composable
private fun <T> ChoiceSetting(
    title: String,
    summary: String?,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    SettingRow(title, summary) {
        Box {
            OutlinedButton({ expanded = true }) {
                Text(options.find { it.first == selected }?.second ?: selected.toString())
                AppIcon(Res.drawable.ic_arrow_drop_down, null)
            }
            DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = 480.dp)) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(
                        { Text(text, fontWeight = if (value == selected) FontWeight.Bold else null) },
                        {
                            expanded = false
                            onSelect(value)
                        }
                    )
                }
            }
        }
    }
}

// endregion
// region Online profile

@Composable
private fun ProfileSection() {
    val app = LocalApp.current
    val status by app.sync.status.collectAsState()
    Section("Online profile") {
        when (val current = status) {
            is SyncStatus.SignedIn -> SignedInProfile(current)
            SyncStatus.SignedOut -> SignInForm()
        }
    }
}

@Composable
private fun SignedInProfile(status: SyncStatus.SignedIn) {
    val app = LocalApp.current
    var leaving by remember { mutableStateOf(false) }
    if (leaving) {
        ConfirmDialog(
            "Sign out?",
            "Your subscriptions and playlists stay on this computer and in your profile, " +
                "but are no longer kept in sync.",
            "Sign out",
            { leaving = false }
        ) { app.run { app.sync.signOut() } }
    }
    Text("Signed in as ${status.username}", style = MaterialTheme.typography.titleMedium)
    Hint(status.serverUrl)
    val error = status.error
    when {
        error != null -> Text("The last sync failed: $error", color = MaterialTheme.colorScheme.error)
        status.lastSync > 0 -> Hint("Last sync: ${formatAge(status.lastSync)}")
    }
    Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Button({ app.scope.launch { app.sync.syncNow() } }, enabled = !status.running) { Text("Sync now") }
        OutlinedButton({ leaving = true }) { Text("Sign out…") }
        if (status.running) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
    Hint(
        "Subscriptions, playlists and bookmarked playlists are synced after every change and every " +
            "five minutes. The history stays on this computer."
    )
}

@Composable
private fun SignInForm() {
    val app = LocalApp.current
    var server by retain("server") { mutableStateOf("") }
    var username by retain("username") { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val submit = { register: Boolean ->
        running = true
        error = null
        app.scope.launch {
            try {
                app.sync.signIn(server, username, password, register)
                password = ""
            } catch (e: CancellationException) {
                throw e
            } catch (e: UnknownCertificateException) {
                server = e.pinnedUrl // Accepted when the user signs in again
                error = e.message
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                running = false
            }
        }
        Unit
    }

    Hint(
        "Sign in to your own sync server to have the same subscriptions and playlists on all your " +
            "devices. What you have here is combined with what is in the profile, nothing gets lost."
    )
    AppTextField(
        server,
        { server = it },
        "Server",
        Modifier.fillMaxWidth(),
        placeholder = "https://computer.tailnet.ts.net or http://localhost:8787"
    )
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        AppTextField(username, { username = it }, "Username", Modifier.weight(1f))
        AppTextField(
            password,
            { password = it },
            "Password",
            Modifier.weight(1f),
            visualTransformation = PasswordVisualTransformation()
        )
    }
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    val complete = server.isNotBlank() && username.isNotBlank() && password.isNotEmpty() && !running
    Row(Modifier, Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
        Button({ submit(false) }, enabled = complete) { Text("Sign in") }
        FilledTonalButton({ submit(true) }, enabled = complete) { Text("Create account") }
        if (running) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
    }
}

// endregion

private fun chooseFile(title: String, mode: Int, name: String): Path? {
    val dialog = FileDialog(null as Frame?, title, mode)
    dialog.file = name
    dialog.isVisible = true // Returns when the dialog is closed
    return dialog.file?.let { Path.of(dialog.directory.orEmpty(), it) }
}

@Composable
private fun BackupSection() {
    val app = LocalApp.current
    Section("Backup") {
        Hint(
            "Import a backup of NewPipe for Android (Settings › Backup and restore › Export database) " +
                "or a list of subscriptions (.json). Everything is added to what you already have."
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button({
                val file = chooseFile("Import", FileDialog.LOAD, "*.zip;*.json") ?: return@Button
                app.run {
                    val result = app.backup.import(file)
                    app.message(
                        "Imported ${plural(result.subscriptions.toLong(), "subscription")}, " +
                            "${plural(result.playlists.toLong(), "playlist")}, " +
                            "${plural(result.bookmarks.toLong(), "bookmarked playlist")} and " +
                            plural(result.history.toLong(), "history entry", "history entries")
                    )
                }
            }) { Text("Import…") }
            OutlinedButton({
                val chosen = chooseFile("Export", FileDialog.SAVE, "NewPipeData-${LocalDate.now()}.zip")
                    ?: return@OutlinedButton
                val file = if (chosen.fileName.toString().contains('.')) {
                    chosen
                } else {
                    chosen.resolveSibling("${chosen.fileName}.zip")
                }
                app.run("Saved as $file") { app.backup.export(file) }
            }) { Text("Export…") }
        }
    }
}

@Composable
private fun AppearanceSection() {
    val settings = koinInject<Settings>()
    var theme by remember {
        mutableStateOf(
            settings.getString(AppearancePreferences.KEY_THEME, AppearancePreferences.DEFAULT_THEME)
        )
    }
    Section("Appearance") {
        ChoiceSetting(
            "Theme",
            null,
            listOf(
                AppearancePreferences.THEME_AUTO_DEVICE to "Like Windows",
                AppearancePreferences.THEME_LIGHT to "Light",
                AppearancePreferences.THEME_DARK to "Dark",
                AppearancePreferences.THEME_BLACK to "Black"
            ),
            theme
        ) {
            theme = it
            settings.putString(AppearancePreferences.KEY_THEME, it)
        }
    }
}

@Composable
private fun PlaybackSection() {
    val app = LocalApp.current
    var maxHeight by remember { mutableStateOf(app.settings.maxHeight) }
    Section("Playback") {
        ChoiceSetting(
            "Preferred resolution",
            "The next lower one is used if a video does not have it",
            listOf(2160, 1440, 1080, 720, 480, 360, 240, 144).map { it to "${it}p" },
            maxHeight
        ) {
            maxHeight = it
            app.settings.maxHeight = it
        }
        SwitchSetting(
            "Autoplay",
            "Play a related video when the queue has ended",
            app.settings::autoplayRelated
        )
        SwitchSetting(
            "Remember history",
            "Keep watched videos, playback positions and searches on this computer",
            app.settings::keepHistory
        )
    }
}

private fun chooseFolder(current: Path): Path? {
    runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    val chooser = JFileChooser(current.toFile())
    chooser.dialogTitle = "Folder for music"
    chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
    val parent = Window.getWindows().firstOrNull { it.isActive }
    val chosen = chooser.showDialog(parent, "Choose folder") == JFileChooser.APPROVE_OPTION
    return if (chosen) chooser.selectedFile.toPath() else null
}

@Composable
private fun DownloadSection() {
    val app = LocalApp.current
    var format by remember { mutableStateOf(app.settings.musicFormat) }
    var folder by remember { mutableStateOf(app.musicFolder) }
    val update = remember { YtDlpUpdate(app) }
    var updates by remember { mutableIntStateOf(0) }
    val version by produceState<String?>(null, updates) { value = app.ytDlp.version() }
    val downloads by app.downloads.downloads.collectAsState()
    Section("Downloads") {
        ChoiceSetting(
            "Format of music",
            "Title, artist, album and cover are always included",
            AudioFormat.entries.map { it.name to it.label },
            format
        ) {
            format = it
            app.settings.musicFormat = it
        }
        SettingRow("Folder", "$folder") {
            OutlinedButton({
                chooseFolder(folder)?.let {
                    app.settings.musicFolder = "$it"
                    folder = it
                }
            }) { Text("Change…") }
        }
        val progress = update.progress
        SettingRow(
            "yt-dlp",
            when {
                progress != null -> "Updating… ${(progress * 100).toInt()} %"
                !app.ytDlp.isInstalled -> "Is fetched before the first download"
                else -> "Version ${version ?: "…"}. Also helps out when a video does not play. " +
                    "Update it when downloads stop working."
            }
        ) {
            // Windows does not let anyone replace a program that is running
            OutlinedButton(
                {
                    update.start { new ->
                        updates++
                        app.message(if (new) "yt-dlp has been updated" else "yt-dlp is up to date")
                    }
                },
                enabled = progress == null && downloads.none { it.isActive }
            ) { Text(if (app.ytDlp.isInstalled) "Update" else "Download") }
        }
        update.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (app.ytDlp.ffmpeg == null) {
            Text(
                "FFmpeg is missing. Install it with “winget install Gyan.FFmpeg” and start NewPipe again.",
                color = MaterialTheme.colorScheme.error
            )
        }
        if (app.ytDlp.node == null) {
            Hint(
                "Node.js is missing. YouTube may not offer all songs without it. Install it with " +
                    "“winget install OpenJS.NodeJS.LTS” and start NewPipe again."
            )
        }
    }
}

private const val SYSTEM = ""

@Composable
private fun ContentSection() {
    val app = LocalApp.current
    var language by remember { mutableStateOf(app.settings.language) }
    var country by remember { mutableStateOf(app.settings.country) }
    val languages = remember {
        listOf(SYSTEM to "Like Windows") + Extraction.service(0).supportedLocalizations
            .map { it.localizationCode to Locale.forLanguageTag(it.localizationCode).getDisplayName(Locale.ENGLISH) }
            .sortedBy { it.second }
    }
    val countries = remember {
        listOf(SYSTEM to "Like Windows") + Extraction.service(0).supportedCountries
            .map { it.countryCode to Locale.of("", it.countryCode).getDisplayCountry(Locale.ENGLISH) }
            .sortedBy { it.second }
    }
    Section("Content") {
        ChoiceSetting("Language of titles and descriptions", "If the service offers a translation", languages, language) {
            language = it
            app.settings.language = it
            Extraction.init(it, country)
        }
        ChoiceSetting("Country", "For trending videos and restrictions", countries, country) {
            country = it
            app.settings.country = it
            Extraction.init(language, it)
        }
        SwitchSetting(
            "Fast update of What's new",
            "Loads many subscriptions much faster, but without the duration of the videos",
            app.settings::fastFeed
        )
    }
}

@Composable
private fun AboutSection() {
    val app = LocalApp.current
    Section("About") {
        Hint(
            "This is an unofficial Windows version, built from the source code of NewPipe. The NewPipe " +
                "team does not know it and gives no support for it. Free software under the GPL, " +
                "version 3 or later."
        )
        Row(Modifier, Arrangement.spacedBy(12.dp)) {
            OutlinedButton({ app.navigator.open(Screen.About) }) { Text("About NewPipe and licenses") }
            TextButton({ app.openInBrowser("https://github.com/TeamNewPipe/NewPipe") }) { Text("NewPipe on GitHub") }
        }
    }
}
