package com.nobi.scan.update

import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.edit
import com.nobi.scan.ui.components.rememberNobiHaptics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

internal class UpdateControls(private val context: Context, private val scope: CoroutineScope) {
    private val client = GitHubUpdates(context)
    private val preferences = context.getSharedPreferences("github_updates", Context.MODE_PRIVATE)
    private var operation: Job? = null
    var visible by mutableStateOf(false)
        private set
    var available by mutableStateOf<GitHubUpdate?>(null)
        private set
    var progress by mutableStateOf<Float?>(null)
        private set
    var status by mutableStateOf("Check GitHub for a newer release.")
        private set
    var busy by mutableStateOf(false)
        private set
    var downloaded by mutableStateOf<File?>(null)
        private set
    var reinstallNotice by mutableStateOf<UpdateDownloadResult.SavedToDownloadsForReinstall?>(null)
        private set

    fun check(manual: Boolean) {
        if (manual) visible = true
        if (busy) return
        busy = true
        status = "Checking GitHub…"
        operation = scope.launch {
            try {
                val candidate = client.check()
                if (candidate != available) {
                    downloaded = null
                    reinstallNotice = null
                }
                available = candidate
                status = if (available == null) "You’re up to date." else "Update available"
                if (!manual && shouldOfferUpdate(candidate?.versionCode, preferences.getLong("offered_code", 0))) {
                    visible = true
                }
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: UpdateUnavailable) {
                status = exception.message.orEmpty()
            } catch (_: Exception) {
                status = "Could not check for updates. Try again later."
            } finally {
                busy = false
            }
        }
    }

    fun download(onReady: () -> Unit, onSavedToDownloads: () -> Unit) {
        val update = available ?: return
        if (busy) return
        downloaded = null
        reinstallNotice = null
        busy = true
        progress = 0f
        status = "Downloading update…"
        operation = scope.launch {
            try {
                when (val result = client.download(update) { progress = it }) {
                    is UpdateDownloadResult.ReadyToInstall -> {
                        downloaded = result.apk
                        status = "Download verified. Ready to install."
                        onReady()
                    }
                    is UpdateDownloadResult.SavedToDownloadsForReinstall -> {
                        reinstallNotice = result
                        status = "Saved to ${result.displayPath}"
                        onSavedToDownloads()
                    }
                }
            } catch (exception: CancellationException) {
                status = "Download cancelled."
                throw exception
            } catch (exception: IOException) {
                status = exception.message?.takeIf { it.isNotBlank() } ?: "Could not verify or download the update."
            } catch (_: Exception) {
                status = "Could not verify or download the update."
            } finally {
                progress = null
                busy = false
            }
        }
    }

    fun openDownloads(activity: Context) {
        val candidates = listOf(
            Intent(DownloadManager.ACTION_VIEW_DOWNLOADS),
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(
                    Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload"),
                    "vnd.android.document/directory"
                ),
            Intent(Intent.ACTION_GET_CONTENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/vnd.android.package-archive")
        )
        for (intent in candidates) {
            if (activity !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                activity.startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
        Toast.makeText(activity, "Open your file manager and check Downloads.", Toast.LENGTH_LONG).show()
    }

    fun install(activity: Context) {
        val apk = downloaded?.takeIf { it.isFile }
        if (apk == null) {
            downloaded = null
            status = "The cached APK is gone. Download the update again."
            return
        }
        try {
            if (!activity.packageManager.canRequestPackageInstalls()) {
                val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
                activity.startActivity(settings)
                status = "After allowing installs from Nobi Scan, return and tap Install."
                return
            }
            val uri = FileProvider.getUriForFile(activity, "${context.packageName}.documents", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        } catch (_: ActivityNotFoundException) {
            status = "Android’s package installer is unavailable."
        } catch (_: SecurityException) {
            status = "Android blocked installation from this source."
        }
    }

    fun markOffered(code: Long) {
        if (code > preferences.getLong("offered_code", 0)) preferences.edit { putLong("offered_code", code) }
    }

    fun close() {
        visible = false
        if (progress != null) operation?.cancel()
    }
}

internal fun shouldOfferUpdate(versionCode: Long?, offeredCode: Long): Boolean =
    versionCode != null && versionCode > offeredCode

@Composable
internal fun rememberUpdateControls(): UpdateControls {
    val context = androidx.compose.ui.platform.LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val controls = remember(context, scope) { UpdateControls(context, scope) }
    // Run once when the main activity is created. Returning from another activity keeps this effect.
    LaunchedEffect(controls) { controls.check(manual = false) }
    return controls
}

@Composable
internal fun UpdateDialog(controls: UpdateControls) {
    if (!controls.visible) return
    val context = androidx.compose.ui.platform.LocalContext.current
    val haptics = rememberNobiHaptics()
    val update = controls.available
    val reinstall = controls.reinstallNotice
    LaunchedEffect(update?.versionCode) {
        update?.let { controls.markOffered(it.versionCode) }
    }
    AlertDialog(
        onDismissRequest = haptics.onTap(controls::close),
        title = {
            Text(
                when {
                    reinstall != null -> "Install public release ${update?.tag?.removePrefix("v").orEmpty()}"
                    update == null -> "App updates"
                    else -> "Nobi Scan ${update.tag.removePrefix("v")} available"
                }
            )
        },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (reinstall != null) {
                    Text(
                        "This public release uses a different signing key than your current build, so it cannot overwrite this app directly."
                    )
                    Text("Saved to ${reinstall.displayPath}")
                    Text(
                        "1. Export any saved PDFs you want to keep.\n" +
                            "2. Uninstall this version.\n" +
                            "3. Open Downloads in your file manager and install the public release APK."
                    )
                } else {
                    Text(controls.status)
                    if (update != null) {
                        Text("Download · ${Formatter.formatFileSize(context, update.bytes)}")
                        Text("What’s new", style = MaterialTheme.typography.titleSmall)
                        Text(update.notes.ifBlank { "This release has no changelog." })
                    }
                    controls.progress?.let { fraction ->
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = haptics.onTap(controls::close)) {
                Text(when {
                    controls.progress != null -> "Cancel download"
                    reinstall != null -> "Close"
                    update != null -> "Later"
                    else -> "Close"
                })
            }
        },
        confirmButton = {
            val ready = controls.downloaded != null
            TextButton(
                enabled = !controls.busy,
                onClick = haptics.onTap {
                    when {
                        reinstall != null -> controls.openDownloads(context)
                        ready -> controls.install(context)
                        update != null -> controls.download(
                            onReady = {
                                haptics.confirm()
                                controls.install(context)
                            },
                            onSavedToDownloads = {
                                haptics.confirm()
                                controls.openDownloads(context)
                            }
                        )
                        else -> controls.check(manual = true)
                    }
                }
            ) {
                Text(
                    when {
                        reinstall != null -> "Open Downloads"
                        ready || update != null -> "Install now"
                        else -> "Check again"
                    }
                )
            }
        }
    )
}
