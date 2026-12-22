package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.InstallMobile
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.R
import com.example.engine.ExtractedApkEntry
import com.example.engine.FormatUtils
import com.example.engine.UsedZipEntry
import com.example.ui.theme.LocalStatusColors
import java.io.File

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalZipTab(
  state: ZipUiState,
  onPickZip: (android.net.Uri) -> Unit,
  onSetOutputTree: (android.net.Uri?) -> Unit,
  onInstallApk: (File) -> Unit,
  onDeleteApk: (ExtractedApkEntry) -> Unit,
  onDeleteUsedZip: (UsedZipEntry) -> Unit,
  onClearUsedZips: () -> Unit,
  onMessage: (String) -> Unit,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current

  val zipPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) onPickZip(uri)
    }

  val folderPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) onSetOutputTree(uri)
    }

  val copyText: (String, String, String) -> Unit = { label, value, feedback ->
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, value))
    onMessage(feedback)
  }

  val shareFile: (File) -> Unit = { file ->
    runCatching {
      val contentUri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
      val mime =
        when (file.extension.lowercase()) {
          "apk" -> "application/vnd.android.package-archive"
          "zip" -> "application/zip"
          else -> "application/octet-stream"
        }
      val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
          type = mime
          putExtra(Intent.EXTRA_STREAM, contentUri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      context.startActivity(Intent.createChooser(shareIntent, "Share ${file.name}"))
    }.onFailure {
      onMessage("Could not share ${file.name}")
    }
  }

  val totalUsedZipBytes = remember(state.usedZips) { state.usedZips.sumOf { it.sizeBytes } }

  LazyColumn(
    modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 18.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    item {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = "APK EXTRACTOR",
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.primary,
        )
        Text(
          text = ".zip Installer",
          style = MaterialTheme.typography.displaySmall,
          color = MaterialTheme.colorScheme.onBackground,
        )
      }
    }

    // Pick .zip & Optional Mirror Folder Card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          val isExtracting = state.status is ExtractionStatus.Extracting
          Button(
            onClick = {
              zipPicker.launch(
                arrayOf(
                  "application/zip",
                  "application/x-zip-compressed",
                  "application/octet-stream",
                ),
              )
            },
            enabled = !isExtracting,
            modifier = Modifier.fillMaxWidth().height(52.dp).testTag("choose_zip_button"),
          ) {
            if (isExtracting) {
              CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text("Extracting APK…", maxLines = 1)
            } else {
              Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
              Spacer(modifier = Modifier.width(8.dp))
              Text("Pick .zip & Extract APK", maxLines = 1)
            }
          }

          Text(
            text = "Extracts only .apk files directly into apks/ with no nested subfolders. Processed .zips are placed in used_zips/ so you can access or clear them anytime.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )

          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OutlinedButton(
              onClick = { folderPicker.launch(null) },
              modifier = Modifier.weight(1f).height(48.dp).testTag("choose_output_folder_button"),
            ) {
              Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(18.dp))
              Spacer(modifier = Modifier.width(6.dp))
              Text(
                text = state.safOutputLabel ?: "Optional APK Mirror Folder",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            if (state.safOutputTreeUri != null) {
              IconButton(
                onClick = { onSetOutputTree(null) },
                modifier = Modifier.testTag("clear_output_folder_button"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.Close,
                  contentDescription = stringResource(R.string.action_clear_folder),
                  modifier = Modifier.size(20.dp),
                )
              }
            }
          }
        }
      }
    }

    // Flat Extracted APKs Section
    item {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "EXTRACTED APKS (${state.extractedApks.size})",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          if (state.apksDirPath.isNotBlank()) {
            Text(
              text = state.apksDirPath,
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }
        if (state.apksDirPath.isNotBlank()) {
          IconButton(
            onClick = { copyText("APKs Folder Path", state.apksDirPath, "APKs folder path copied") },
            modifier = Modifier.testTag("copy_apks_path_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.ContentCopy,
              contentDescription = stringResource(R.string.cd_copy_path),
              modifier = Modifier.size(18.dp),
            )
          }
        }
      }
    }

    if (state.extractedApks.isEmpty()) {
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(
            modifier = Modifier.padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Image(
              painter = painterResource(R.drawable.empty_archives_art_1797822588703),
              contentDescription = stringResource(R.string.cd_empty_archives),
              contentScale = ContentScale.Crop,
              modifier = Modifier.fillMaxWidth().height(120.dp).clip(MaterialTheme.shapes.medium),
            )
            Text(
              text = "No extracted APKs yet",
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = "GitHub APK downloads and picked local .zip files unpack straight into apks/ here.",
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    } else {
      items(state.extractedApks, key = { it.filePath }) { apk ->
        FlatApkCard(
          apk = apk,
          onInstall = onInstallApk,
          onShare = shareFile,
          onDelete = { onDeleteApk(apk) },
          onCopySha = { sha -> copyText("APK SHA-256", sha, "APK SHA-256 copied") },
        )
      }
    }

    // Accessible Temporary Used .zips Folder Card
    item {
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Row(
              modifier = Modifier.weight(1f),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Icon(
                imageVector = Icons.Outlined.FolderZip,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
              )
              Column(modifier = Modifier.weight(1f)) {
                Text(
                  text = "Used .zips (Temp Folder)",
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text =
                    if (state.usedZips.isEmpty()) "0 files · Empty"
                    else "${state.usedZips.size} file(s) · ${FormatUtils.formatBytes(totalUsedZipBytes)}",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
            if (state.usedZipsDirPath.isNotBlank()) {
              IconButton(
                onClick = {
                  copyText("Used ZIPs Folder Path", state.usedZipsDirPath, "Used .zips folder path copied")
                },
                modifier = Modifier.testTag("copy_used_zips_path_button"),
              ) {
                Icon(
                  imageVector = Icons.Outlined.ContentCopy,
                  contentDescription = stringResource(R.string.cd_copy_path),
                  modifier = Modifier.size(18.dp),
                )
              }
            }
          }

          if (state.usedZipsDirPath.isNotBlank()) {
            Surface(
              modifier = Modifier.fillMaxWidth(),
              shape = MaterialTheme.shapes.small,
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            ) {
              Text(
                text = state.usedZipsDirPath,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
              )
            }
          }

          FilledTonalButton(
            onClick = onClearUsedZips,
            enabled = state.usedZips.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().height(48.dp).testTag("clear_used_zips_button"),
          ) {
            Icon(Icons.Outlined.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text =
                if (state.usedZips.isEmpty()) "Used .zips Folder Empty"
                else "Clear Used .zips (${FormatUtils.formatBytes(totalUsedZipBytes)})",
              maxLines = 1,
            )
          }

          if (state.usedZips.isNotEmpty()) {
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
              state.usedZips.forEach { zip ->
                val zipFile = remember(zip.filePath) { File(zip.filePath) }
                Row(
                  modifier = Modifier.fillMaxWidth().testTag("used_zip_row_${zip.fileName}"),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.FolderZip,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                  )
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = zip.fileName,
                      style = MaterialTheme.typography.bodyMedium,
                      color = MaterialTheme.colorScheme.onSurface,
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                      text = "${FormatUtils.formatBytes(zip.sizeBytes)} · ${FormatUtils.formatRelativeTime(zip.lastModified)}",
                      style = MaterialTheme.typography.labelSmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                  IconButton(
                    onClick = { shareFile(zipFile) },
                    modifier = Modifier.testTag("share_used_zip_${zip.fileName}"),
                  ) {
                    Icon(
                      imageVector = Icons.Outlined.Share,
                      contentDescription = stringResource(R.string.cd_share_used_zip),
                      modifier = Modifier.size(18.dp),
                    )
                  }
                  IconButton(
                    onClick = { onDeleteUsedZip(zip) },
                    modifier = Modifier.testTag("delete_used_zip_${zip.fileName}"),
                  ) {
                    Icon(
                      imageVector = Icons.Outlined.DeleteOutline,
                      contentDescription = stringResource(R.string.cd_delete_used_zip),
                      tint = statusColors.error,
                      modifier = Modifier.size(18.dp),
                    )
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlatApkCard(
  apk: ExtractedApkEntry,
  onInstall: (File) -> Unit,
  onShare: (File) -> Unit,
  onDelete: () -> Unit,
  onCopySha: (String) -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val apkFile = remember(apk.filePath) { File(apk.filePath) }

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("extracted_apk_card_${apk.fileName}"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.Android,
          contentDescription = null,
          tint = statusColors.success,
          modifier = Modifier.size(22.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = apk.fileName,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          if (apk.packageName.isNotBlank()) {
            Text(
              text =
                if (apk.versionName.isNotBlank()) "${apk.packageName} · v${apk.versionName}"
                else apk.packageName,
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          Text(
            text =
              "${FormatUtils.formatBytes(apk.sizeBytes)} · SHA ${FormatUtils.shortHash(apk.sha256, 10)} · " +
                FormatUtils.formatRelativeTime(apk.lastModified),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        TextButton(
          onClick = { onCopySha(apk.sha256) },
          modifier = Modifier.height(48.dp).testTag("copy_sha_${apk.fileName}"),
        ) {
          Icon(
            Icons.Outlined.ContentCopy,
            contentDescription = stringResource(R.string.cd_copy_hash),
            modifier = Modifier.size(16.dp),
          )
        }
        IconButton(
          onClick = onDelete,
          modifier = Modifier.testTag("delete_apk_${apk.fileName}"),
        ) {
          Icon(
            imageVector = Icons.Outlined.DeleteOutline,
            contentDescription = stringResource(R.string.cd_delete_apk),
            tint = statusColors.error,
            modifier = Modifier.size(20.dp),
          )
        }
      }

      if (apk.abis.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
          apk.abis.forEach { abi ->
            Surface(shape = MaterialTheme.shapes.small, color = statusColors.successContainer) {
              Text(
                text = abi,
                style = MaterialTheme.typography.labelSmall,
                color = statusColors.success,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
              )
            }
          }
        }
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
          onClick = { onInstall(apkFile) },
          modifier = Modifier.weight(1f).height(48.dp).testTag("install_local_${apk.fileName}"),
        ) {
          Icon(Icons.Outlined.InstallMobile, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Install", maxLines = 1)
        }
        OutlinedButton(
          onClick = { onShare(apkFile) },
          modifier = Modifier.weight(1f).height(48.dp).testTag("share_local_${apk.fileName}"),
        ) {
          Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Share", maxLines = 1)
        }
      }
    }
  }
}
