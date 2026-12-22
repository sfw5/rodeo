package com.example.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.engine.ApkArtifactInfo
import com.example.engine.ExtractedFolderSummary
import com.example.engine.FormatUtils
import com.example.ui.theme.LocalStatusColors
import com.example.widget.WidgetSyncEngine
import java.io.File

@Composable
fun MainScreen(viewModel: ZipAppViewModel) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val snackbarHostState = remember { SnackbarHostState() }

  val zipPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri != null) {
        viewModel.extractZip(uri)
      }
    }

  val folderPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
      if (uri != null) {
        viewModel.setOutputTree(uri)
      }
    }

  LaunchedEffect(Unit) {
    WidgetSyncEngine.registerGeneratedPreview(context)
    viewModel.snackbarEvents.collect { msg -> snackbarHostState.showSnackbar(msg) }
  }

  val selectedFolder =
    remember(state.extractedFolders, state.selectedFolderPath) {
      state.extractedFolders.firstOrNull { it.folderPath == state.selectedFolderPath }
    }

  val copyText: (String, String, String) -> Unit = { label, text, confirmation ->
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    viewModel.emitMessage(confirmation)
  }

  val shareFile: (File) -> Unit = { file ->
    runCatching {
      val contentUri =
        FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
      val mime =
        if (file.extension.equals("apk", ignoreCase = true)) {
          "application/vnd.android.package-archive"
        } else {
          "application/octet-stream"
        }
      val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
          type = mime
          putExtra(Intent.EXTRA_STREAM, contentUri)
          addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
      context.startActivity(Intent.createChooser(shareIntent, "Share ${file.name}"))
    }.onFailure {
      viewModel.emitMessage("Could not share ${file.name}")
    }
  }

  Scaffold(
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(snackbarHostState) },
  ) { innerPadding ->
    Box(
      modifier = Modifier.fillMaxSize().padding(innerPadding),
      contentAlignment = Alignment.TopCenter,
    ) {
      LazyColumn(
        modifier = Modifier.widthIn(max = 600.dp).fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
      ) {
        // Header
        item {
          Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              Box(
                modifier =
                  Modifier.size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primary),
              )
              Text(
                text = "ZIP EXTRACTOR · BUILD WIDGET",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
              )
            }
            Text(
              text = stringResource(R.string.app_name),
              style = MaterialTheme.typography.displaySmall,
              color = MaterialTheme.colorScheme.onBackground,
            )
            Text(
              text = stringResource(R.string.subtitle_zip_tool),
              style = MaterialTheme.typography.bodyMedium,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }

        // Primary Picker Hero Card
        item {
          Surface(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            tonalElevation = 2.dp,
          ) {
            Box(
              modifier =
                Modifier.fillMaxWidth()
                  .background(
                    Brush.linearGradient(
                      colors =
                        listOf(
                          MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
                          MaterialTheme.colorScheme.surface,
                        ),
                    ),
                  )
                  .padding(20.dp),
            ) {
              Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                  Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.primaryContainer,
                  ) {
                    Box(
                      modifier = Modifier.size(48.dp),
                      contentAlignment = Alignment.Center,
                    ) {
                      Icon(
                        imageVector = Icons.Outlined.FolderZip,
                        contentDescription = stringResource(R.string.cd_pick_zip),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(26.dp),
                      )
                    }
                  }
                  Column(modifier = Modifier.weight(1f)) {
                    Text(
                      text = "Extract & Inspect .zip",
                      style = MaterialTheme.typography.titleLarge,
                      color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                      text = "Pick any build archive to unpack safely, verify SHA-256, and inspect APKs.",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                  }
                }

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
                    Text("Extracting…", maxLines = 1)
                  } else {
                    Icon(
                      imageVector = Icons.Outlined.FolderOpen,
                      contentDescription = null,
                      modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.action_choose_zip), maxLines = 1)
                  }
                }

                Row(
                  modifier = Modifier.fillMaxWidth(),
                  verticalAlignment = Alignment.CenterVertically,
                  horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                  OutlinedButton(
                    onClick = { folderPicker.launch(null) },
                    modifier = Modifier.weight(1f).height(48.dp).testTag("choose_output_folder_button"),
                  ) {
                    Icon(
                      imageVector = Icons.Outlined.SaveAlt,
                      contentDescription = null,
                      modifier = Modifier.size(18.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                      text = state.safOutputLabel ?: "Optional Output Folder",
                      maxLines = 1,
                      overflow = TextOverflow.Ellipsis,
                    )
                  }
                  if (state.safOutputTreeUri != null) {
                    IconButton(
                      onClick = { viewModel.setOutputTree(null) },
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
        }

        // Build Progress Widget Card
        item {
          BuildWidgetCard(
            state = state,
            onAddRepo = viewModel::addTrackedRepo,
            onRemoveRepo = viewModel::removeTrackedRepo,
            onRefresh = viewModel::refreshWidgetBuilds,
            onDownloadRepo = viewModel::downloadWidgetRepo,
            onDownloadAllReady = viewModel::downloadAllReadyRepos,
            onSaveToken = viewModel::saveAndVerifyToken,
            onToggleNotifications = viewModel::setWidgetNotificationsEnabled,
            onOpenStagedFolder = viewModel::focusExtractedFolder,
            onMessage = viewModel::emitMessage,
          )
        }

        // Extraction Status Feedback
        item {
          AnimatedVisibility(
            visible = state.status is ExtractionStatus.Ready || state.status is ExtractionStatus.Error,
            enter = fadeIn(),
            exit = fadeOut(),
          ) {
            when (val status = state.status) {
              is ExtractionStatus.Error -> {
                Surface(
                  modifier = Modifier.fillMaxWidth(),
                  shape = MaterialTheme.shapes.medium,
                  color = statusColors.errorContainer,
                  border = BorderStroke(1.dp, statusColors.error.copy(alpha = 0.4f)),
                ) {
                  Row(
                    modifier = Modifier.padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                  ) {
                    Icon(
                      imageVector = Icons.Outlined.ErrorOutline,
                      contentDescription = null,
                      tint = statusColors.error,
                      modifier = Modifier.size(20.dp),
                    )
                    Text(
                      text = status.message,
                      style = MaterialTheme.typography.bodySmall,
                      color = statusColors.error,
                      modifier = Modifier.weight(1f),
                    )
                  }
                }
              }

              is ExtractionStatus.Ready -> {
                Surface(
                  modifier = Modifier.fillMaxWidth(),
                  shape = MaterialTheme.shapes.medium,
                  color = statusColors.successContainer,
                  border = BorderStroke(1.dp, statusColors.success.copy(alpha = 0.35f)),
                ) {
                  Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                  ) {
                    Row(
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                      Icon(
                        imageVector = Icons.Outlined.CheckCircle,
                        contentDescription = null,
                        tint = statusColors.success,
                        modifier = Modifier.size(20.dp),
                      )
                      Text(
                        text = status.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                      )
                    }
                    Text(
                      text =
                        "${status.result.extractedFileCount} file(s) · " +
                          FormatUtils.formatBytes(status.result.totalExtractedBytes) +
                          if (status.result.mirroredToSaf) " · copied to folder" else "",
                      style = MaterialTheme.typography.bodySmall,
                      color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                      modifier = Modifier.fillMaxWidth(),
                      verticalAlignment = Alignment.CenterVertically,
                      horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                      Text(
                        text = "SHA-256: ${FormatUtils.shortHash(status.result.sha256, 18)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = statusColors.success,
                        modifier = Modifier.weight(1f),
                      )
                      TextButton(
                        onClick = {
                          copyText("ZIP SHA-256", status.result.sha256, "SHA-256 copied")
                        },
                        modifier = Modifier.height(48.dp).testTag("copy_zip_sha_button"),
                      ) {
                        Icon(
                          imageVector = Icons.Outlined.ContentCopy,
                          contentDescription = stringResource(R.string.cd_copy_hash),
                          modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Copy")
                      }
                    }
                  }
                }
              }

              else -> Unit
            }
          }
        }

        // Selected Extracted Folder Details
        if (selectedFolder != null) {
          item {
            SelectedFolderDetailCard(
              folder = selectedFolder,
              hasOutputFolder = state.safOutputTreeUri != null,
              onCopyTermux = { file ->
                val cmd = viewModel.buildTermuxCommand(file.absolutePath)
                copyText("Termux command", cmd, "Copied: $cmd")
              },
              onShare = shareFile,
              onSaveToFolder = viewModel::saveFileToOutputFolder,
              onDelete = { viewModel.deleteFolder(selectedFolder) },
            )
          }
        }

        // History Header
        item {
          Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
          ) {
            Text(
              text = "EXTRACTED ARCHIVES (${state.extractedFolders.size})",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.primary,
            )
            if (state.isLoadingFolders) {
              CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
            }
          }
        }

        if (state.extractedFolders.isEmpty()) {
          item {
            Surface(
              modifier = Modifier.fillMaxWidth(),
              shape = MaterialTheme.shapes.large,
              color = MaterialTheme.colorScheme.surface,
              border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
              Column(
                modifier = Modifier.padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Image(
                  painter = painterResource(R.drawable.empty_archives_art_1797822588703),
                  contentDescription = stringResource(R.string.cd_empty_archives),
                  contentScale = ContentScale.Crop,
                  modifier =
                    Modifier.fillMaxWidth()
                      .height(140.dp)
                      .clip(MaterialTheme.shapes.medium),
                )
                Text(
                  text = "No archives extracted yet",
                  style = MaterialTheme.typography.titleMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                  text = "Tap Choose .zip File above, or open any .zip directly from your file manager.",
                  style = MaterialTheme.typography.bodySmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
        } else {
          items(state.extractedFolders, key = { it.folderPath }) { folder ->
            val isSelected = folder.folderPath == state.selectedFolderPath
            Surface(
              onClick = { viewModel.selectFolder(folder.folderPath) },
              modifier = Modifier.fillMaxWidth().testTag("extracted_folder_${folder.folderName}"),
              shape = MaterialTheme.shapes.medium,
              color =
                if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                else MaterialTheme.colorScheme.surface,
              border =
                BorderStroke(
                  width = 1.dp,
                  color =
                    if (isSelected) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.outlineVariant,
                ),
            ) {
              Row(
                modifier = Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                Icon(
                  imageVector =
                    if (folder.apkCount > 0) Icons.Outlined.Android else Icons.Outlined.FolderZip,
                  contentDescription = null,
                  tint =
                    if (folder.apkCount > 0) statusColors.success
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                  modifier = Modifier.size(22.dp),
                )
                Column(modifier = Modifier.weight(1f)) {
                  Text(
                    text = folder.folderName,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                  val apkText = if (folder.apkCount > 0) "${folder.apkCount} APK · " else ""
                  Text(
                    text =
                      "$apkText${folder.fileCount} file(s) · " +
                        "${FormatUtils.formatBytes(folder.totalBytes)} · " +
                        FormatUtils.formatRelativeTime(folder.lastModified),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                  )
                }
                IconButton(
                  onClick = { viewModel.deleteFolder(folder) },
                  modifier = Modifier.testTag("delete_folder_${folder.folderName}"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.DeleteOutline,
                    contentDescription = stringResource(R.string.cd_delete_folder),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                  )
                }
              }
            }
          }
        }

        // Creator Program Compliance Note
        item {
          Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            Icon(
              imageVector = Icons.Outlined.Shield,
              contentDescription = null,
              tint = statusColors.success,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = "Direct in-app APK installation is omitted for Google Play Creator Program compliance. Use Share or Termux Cmd to hand off any extracted APK.",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SelectedFolderDetailCard(
  folder: ExtractedFolderSummary,
  hasOutputFolder: Boolean,
  onCopyTermux: (File) -> Unit,
  onShare: (File) -> Unit,
  onSaveToFolder: (File) -> Unit,
  onDelete: () -> Unit,
) {
  val statusColors = LocalStatusColors.current

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = "CONTENTS",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
          )
          Text(
            text = folder.folderName,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        IconButton(
          onClick = onDelete,
          modifier = Modifier.testTag("delete_selected_folder_button"),
        ) {
          Icon(
            imageVector = Icons.Outlined.DeleteOutline,
            contentDescription = stringResource(R.string.cd_delete_folder),
            tint = statusColors.error,
            modifier = Modifier.size(20.dp),
          )
        }
      }

      if (folder.apkArtifacts.isNotEmpty()) {
        folder.apkArtifacts.forEach { apk ->
          ApkArtifactCard(
            folderPath = folder.folderPath,
            apk = apk,
            hasOutputFolder = hasOutputFolder,
            onCopyTermux = onCopyTermux,
            onShare = onShare,
            onSaveToFolder = onSaveToFolder,
          )
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          folder.previewFiles.forEach { relPath ->
            val file = File(folder.folderPath, relPath)
            Surface(
              shape = MaterialTheme.shapes.small,
              color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
              modifier = Modifier.fillMaxWidth(),
            ) {
              Row(
                modifier = Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
              ) {
                Text(
                  text = relPath,
                  style = MaterialTheme.typography.labelMedium,
                  color = MaterialTheme.colorScheme.onSurface,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  modifier = Modifier.weight(1f),
                )
                IconButton(
                  onClick = { onShare(file) },
                  modifier = Modifier.testTag("share_file_${file.name}"),
                ) {
                  Icon(
                    imageVector = Icons.Outlined.Share,
                    contentDescription = stringResource(R.string.action_share_file),
                    modifier = Modifier.size(18.dp),
                  )
                }
              }
            }
          }
          if (folder.fileCount > folder.previewFiles.size) {
            Text(
              text = "+ ${folder.fileCount - folder.previewFiles.size} more file(s)",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ApkArtifactCard(
  folderPath: String,
  apk: ApkArtifactInfo,
  hasOutputFolder: Boolean,
  onCopyTermux: (File) -> Unit,
  onShare: (File) -> Unit,
  onSaveToFolder: (File) -> Unit,
) {
  val statusColors = LocalStatusColors.current
  val apkFile = remember(folderPath, apk.relativePath) { File(folderPath, apk.relativePath) }

  Surface(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        Icon(
          imageVector = Icons.Outlined.Android,
          contentDescription = null,
          tint = statusColors.success,
          modifier = Modifier.size(20.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = apk.fileName,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${FormatUtils.formatBytes(apk.sizeBytes)} · SHA ${FormatUtils.shortHash(apk.sha256, 10)}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        BadgeChip(
          text = if (apk.hasManifest) "Manifest" else "No Manifest",
          isPositive = apk.hasManifest,
        )
        BadgeChip(
          text = if (apk.hasDex) "DEX" else "No DEX",
          isPositive = apk.hasDex,
        )
        apk.abis.forEach { abi ->
          BadgeChip(text = abi, isPositive = true)
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        FilledTonalButton(
          onClick = { onCopyTermux(apkFile) },
          modifier = Modifier.weight(1f).height(48.dp).testTag("termux_cmd_${apk.fileName}"),
        ) {
          Icon(Icons.Outlined.Terminal, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text(stringResource(R.string.action_copy_termux), maxLines = 1)
        }
        OutlinedButton(
          onClick = { onShare(apkFile) },
          modifier = Modifier.weight(1f).height(48.dp).testTag("share_apk_${apk.fileName}"),
        ) {
          Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(4.dp))
          Text(stringResource(R.string.action_share_file), maxLines = 1)
        }
      }

      if (hasOutputFolder) {
        OutlinedButton(
          onClick = { onSaveToFolder(apkFile) },
          modifier = Modifier.fillMaxWidth().height(48.dp).testTag("save_apk_${apk.fileName}"),
        ) {
          Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
          Spacer(modifier = Modifier.width(6.dp))
          Text("Copy to Output Folder", maxLines = 1)
        }
      }
    }
  }
}

@Composable
private fun BadgeChip(text: String, isPositive: Boolean) {
  val statusColors = LocalStatusColors.current
  Surface(
    shape = MaterialTheme.shapes.small,
    color = if (isPositive) statusColors.successContainer else statusColors.warningContainer,
  ) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelSmall,
      color = if (isPositive) statusColors.success else statusColors.warning,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
    )
  }
}
