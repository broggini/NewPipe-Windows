/*
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package org.schabi.newpipe.sync

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import com.grack.nanojson.JsonArray
import com.grack.nanojson.JsonObject
import com.grack.nanojson.JsonParser
import com.grack.nanojson.JsonParserException
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import okhttp3.Request
import org.schabi.newpipe.BuildConfig
import org.schabi.newpipe.DownloaderImpl
import org.schabi.newpipe.R

/** Gives the system installer access to the downloaded updates. */
class UpdateFileProvider : FileProvider()

/**
 * Updates of NewPipe Sync, which are published as releases on GitHub by the workflow
 * android-sync.yml. Android only installs them if they are signed with the same key as this app.
 */
object AppUpdates {
    private const val TAG = "AppUpdates"
    private const val REPOSITORY = "broggini/NewPipe-Windows"

    // The same repository has the releases of the Windows app
    private const val RELEASES_URL = "https://api.github.com/repos/$REPOSITORY/releases?per_page=30"
    private const val DOWNLOAD_URL = "https://github.com/$REPOSITORY/releases/download/"
    private const val TAG_PREFIX = "android-v"
    private const val APK_NAME = "NewPipe-Sync.apk"
    private const val INFO_NAME = "NewPipe-Sync.json"
    private const val ENABLED_ONCE_KEY = "sync_updates_enabled_once"
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val DOWNLOADED = Regex("""(\d+)\.apk""")

    /** Whether this is the app that is updated from GitHub. */
    const val IS_SUPPORTED = BuildConfig.BUILD_TYPE == "sync"

    private var wasOffered = false

    internal class Files(val infoUrl: String, val apkUrl: String)

    internal class Version(val code: Int, val sha256: String)

    /**
     * Turns the automatic updates on. Only done once, so they stay off if they are turned off in
     * the settings.
     */
    @JvmStatic
    fun enableOnce(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        if (IS_SUPPORTED && !prefs.getBoolean(ENABLED_ONCE_KEY, false)) {
            prefs.edit {
                putBoolean(ENABLED_ONCE_KEY, true)
                putBoolean(context.getString(R.string.update_app_key), true)
                putBoolean(context.getString(R.string.update_check_consent_key), true)
            }
        }
    }

    /**
     * Looks for a newer version and downloads it, unless that has been done already.
     *
     * @return the downloaded update, or null if this is the newest version
     */
    @Throws(IOException::class)
    fun fetch(context: Context): File? {
        try {
            val files = findNewest(JsonParser.array().from(text(RELEASES_URL))) ?: return null
            val version = parseVersion(JsonParser.`object`().from(text(files.infoUrl)))
            if (version.code <= BuildConfig.VERSION_CODE) return null

            val apk = File(folder(context), "${version.code}.apk")
            if (!apk.exists()) {
                folder(context).deleteRecursively()
                download(files.apkUrl, version.sha256, apk)
            }
            return apk
        } catch (e: JsonParserException) {
            throw IOException("Unexpected answer of GitHub", e)
        }
    }

    /** @return the files of the newest release of the Android app, or null if there is none */
    internal fun findNewest(releases: JsonArray): Files? = releases.filterIsInstance<JsonObject>()
        .filter { !it.getBoolean("draft") && !it.getBoolean("prerelease") }
        .filter { it.getString("tag_name", "").startsWith(TAG_PREFIX) }
        .firstNotNullOfOrNull { release ->
            val urls = release.getArray("assets").filterIsInstance<JsonObject>()
                .associate { it.getString("name") to it.getString("browser_download_url", "") }
                .filterValues { it.startsWith(DOWNLOAD_URL) }
            val info = urls[INFO_NAME]
            val apk = urls[APK_NAME]
            if (info != null && apk != null) Files(info, apk) else null
        }

    @Throws(IOException::class)
    internal fun parseVersion(info: JsonObject): Version {
        val code = info.getInt("versionCode", 0)
        val sha256 = info.getString("sha256", "").lowercase()
        if (code <= 0 || !SHA256.matches(sha256)) throw IOException("Invalid $INFO_NAME")
        return Version(code, sha256)
    }

    private fun request(url: String) = DownloaderImpl.getInstance().client.newCall(
        Request.Builder().url(url).header("User-Agent", "NewPipe-Sync").build()
    )

    private fun text(url: String): String = request(url).execute().use {
        if (!it.isSuccessful) throw IOException("HTTP ${it.code} for $url")
        it.body.string()
    }

    private fun download(url: String, sha256: String, target: File) {
        val folder = target.parentFile!!
        if (!folder.isDirectory && !folder.mkdirs()) throw IOException("Cannot create $folder")
        // Only gets its name when it is complete
        val part = File(folder, "${target.name}.part")
        val digest = MessageDigest.getInstance("SHA-256")
        request(url).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            val input = response.body.byteStream()
            part.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (actual != sha256) {
            part.delete()
            throw IOException("The downloaded update is damaged")
        }
        if (!part.renameTo(target)) throw IOException("Cannot create $target")
    }

    private fun folder(context: Context) = File(context.cacheDir, "updates")

    /** @return an update that has been downloaded, but not installed yet */
    private fun downloaded(context: Context): File? = folder(context).listFiles()?.find { file ->
        val code = DOWNLOADED.matchEntire(file.name)?.groupValues?.get(1)?.toIntOrNull()
        code != null && code > BuildConfig.VERSION_CODE
    }

    /** Asks to install a downloaded update, at most once until the app is started again. */
    @JvmStatic
    fun offerDownloaded(activity: Activity) {
        if (!IS_SUPPORTED || wasOffered) return
        val apk = downloaded(activity)
        if (apk == null) {
            // Remains of the update to this version
            folder(activity).listFiles { file -> DOWNLOADED.matches(file.name) }
                ?.forEach { it.delete() }
            return
        }
        wasOffered = true
        AlertDialog.Builder(activity)
            .setTitle(R.string.app_update_available_notification_title)
            .setMessage(R.string.sync_update_ready)
            .setPositiveButton(R.string.sync_update_install) { _, _ -> install(activity, apk) }
            .setNegativeButton(R.string.sync_update_later, null)
            .show()
    }

    /** @return opens the system installer, which also asks for the permission if it is missing */
    fun installIntent(context: Context, apk: File): Intent = Intent(Intent.ACTION_VIEW)
        .setDataAndType(
            FileProvider.getUriForFile(context, "${context.packageName}.updates", apk),
            "application/vnd.android.package-archive"
        )
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    fun install(context: Context, apk: File) {
        try {
            context.startActivity(installIntent(context, apk))
        } catch (e: ActivityNotFoundException) {
            Log.e(TAG, "This device has no installer", e)
            Toast.makeText(context, R.string.sync_update_failed, Toast.LENGTH_LONG).show()
        }
    }
}
