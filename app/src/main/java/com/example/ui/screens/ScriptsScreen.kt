package com.example.ui.screens

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.OpenInBrowser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.ScriptEntry
import com.example.engine.GitHubArtifact

import com.example.ui.components.ComplianceNoticeStrip
import com.example.ui.theme.LocalStatusColors

private val TRIGGER_OPTIONS = listOf("on_zip_detected", "on_extract_complete", "on_apk_staged")

@Composable
fun ScriptsScreen(
  repoUrl: String,
  scripts: List<ScriptEntry>,
  githubArtifacts: List<GitHubArtifact>,
  isSyncingArtifacts: Boolean,
  onSaveRepoUrl: (String) -> Unit,
  onSyncGitHubArtifacts: () -> Unit,
  onDownloadAndImportArtifact: (GitHubArtifact) -> Unit,
  onSaveScript: (ScriptEntry) -> Unit,
  onToggleScript: (ScriptEntry) -> Unit,
  onDeleteScript: (Long) -> Unit,
  onLoadStarterTemplate: () -> Unit,
  onMessage: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  val context = LocalContext.current
  val statusColors = LocalStatusColors.current
  var repoInput by remember(repoUrl) { mutableStateOf(repoUrl) }
  var editingScript by remember { mutableStateOf<ScriptEntry?>(null) }
  var showEditor by remember { mutableStateOf(false) }

  Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
    LazyColumn(
      modifier = Modifier.widthIn(max = 760.dp).fillMaxSize(),
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      item {
        Row(
          modifier = Modifier.fillMaxWidth(),
          verticalAlignment = Alignment.Bottom,
          horizontalArrangement = Arrangement.SpaceBetween,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "GITHUB ACTIONS & SCRIPTS",
              style = MaterialTheme.typography.labelMedium,
              color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
              text = "Pipeline Sync",
              style = MaterialTheme.typography.displaySmall,
              color = MaterialTheme.colorScheme.onBackground,
            )
          }
          IconButton(
            onClick = {
              editingScript =
                ScriptEntry(
                  name = "",
                  repoReference = "gh-android-watcher/",
                  triggerEvent = TRIGGER_OPTIONS.first(),
                  content = "",
                )
              showEditor = true
            },
            modifier = Modifier.testTag("add_script_button"),
          ) {
            Icon(
              imageVector = Icons.Outlined.Code,
              contentDescription = stringResource(R.string.cd_add_script),
              tint = MaterialTheme.colorScheme.primary,
            )
          }
        }
      }

      item {
        ComplianceNoticeStrip(
          text =
            "Sync compiled online artifacts directly from GitHub Actions releases/workflows. Downloaded artifact zips are queued into the watch inbox and automatically extracted and staged alongside local ZIPs.",
        )
      }

      // Repository Link Card & GitHub Artifact Sync
      item {
        Surface(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.medium,
          color = MaterialTheme.colorScheme.surface,
          border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        ) {
          Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
              text = "GitHub Actions Workflow Sync",
              style = MaterialTheme.typography.titleSmall,
              color = MaterialTheme.colorScheme.onSurface,
            )
            OutlinedTextField(
              value = repoInput,
              onValueChange = { repoInput = it },
              placeholder = { Text("https://github.com/sfw5/gh-android-watcher") },
              singleLine = true,
              modifier = Modifier.fillMaxWidth().testTag("repo_url_input"),
            )
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
              Button(
                onClick = {
                  onSaveRepoUrl(repoInput)
                  onSyncGitHubArtifacts()
                },
                modifier = Modifier.weight(1f).height(48.dp).testTag("sync_artifacts_button"),
              ) {
                if (isSyncingArtifacts) {
                  CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                  Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text("Sync Artifacts", maxLines = 1)
              }
              OutlinedButton(
                onClick = {
                  val target = repoInput.trim()
                  if (target.startsWith("https://") || target.startsWith("http://")) {
                    runCatching {
                      context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                    }.onFailure { onMessage("No browser available to open link") }
                  } else {
                    onMessage("Enter a valid https:// repository URL")
                  }
                },
                modifier = Modifier.height(48.dp).testTag("open_repo_url_button"),
              ) {
                Icon(Icons.Outlined.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Open")
              }
            }
          }
        }
      }

      // Available GitHub Actions Artifacts List
      if (githubArtifacts.isNotEmpty()) {
        item {
          Text(
            text = "Online Compiled Artifacts (${githubArtifacts.size})",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground,
          )
        }
        items(githubArtifacts, key = { it.id }) { art ->
          GitHubArtifactCard(
            artifact = art,
            onDownload = { onDownloadAndImportArtifact(art) },
          )
        }
      }

      item {
        Text(
          text = "Pipeline Scripts",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onBackground,
        )
      }

      if (scripts.isEmpty()) {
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
              Icon(
                imageVector = Icons.Outlined.Code,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(36.dp),
              )
              Text(
                text = "No custom scripts added",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
              )
              Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                  onClick = onLoadStarterTemplate,
                  modifier = Modifier.height(48.dp).testTag("load_template_button"),
                ) {
                  Text("Load Template")
                }
              }
            }
          }
        }
      } else {
        items(scripts, key = { it.id }) { script ->
          ScriptCard(
            script = script,
            onToggle = { onToggleScript(script) },
            onEdit = {
              editingScript = script
              showEditor = true
            },
            onDelete = { onDeleteScript(script.id) },
          )
        }
      }
    }
  }

  if (showEditor && editingScript != null) {
    ScriptEditorDialog(
      initial = editingScript!!,
      onDismiss = {
        showEditor = false
        editingScript = null
      },
      onSave = { updated ->
        onSaveScript(updated)
        showEditor = false
        editingScript = null
      },
    )
  }
}

@Composable
private fun GitHubArtifactCard(
  artifact: GitHubArtifact,
  onDownload: () -> Unit,
) {
  val statusColors = LocalStatusColors.current

  Surface(
    modifier = Modifier.fillMaxWidth().testTag("gh_artifact_${artifact.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Row(
      modifier = Modifier.padding(16.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = artifact.name,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "${artifact.sourceType.uppercase()} · ${artifact.version}",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.primary,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = "${com.example.engine.FormatUtils.formatBytes(artifact.sizeInBytes)} · Created ${artifact.createdAt.take(10)}",
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Button(
        onClick = onDownload,
        modifier = Modifier.height(48.dp).testTag("download_artifact_${artifact.id}"),
      ) {
        Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(modifier = Modifier.width(4.dp))
        Text("Stage", maxLines = 1)
      }
    }
  }
}

@Composable
private fun ScriptCard(
  script: ScriptEntry,
  onToggle: () -> Unit,
  onEdit: () -> Unit,
  onDelete: () -> Unit,
) {
  Surface(
    modifier = Modifier.fillMaxWidth().testTag("script_card_${script.id}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
  ) {
    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Column(modifier = Modifier.weight(1f)) {
          Text(
            text = script.name,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
          Text(
            text = "${script.triggerEvent} · ${script.repoReference}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        Switch(
          checked = script.isEnabled,
          onCheckedChange = { onToggle() },
          modifier = Modifier.testTag("toggle_script_${script.id}"),
        )
      }

      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerLowest)
            .padding(12.dp),
      ) {
        Text(
          text = script.content.ifBlank { "# No script body added" },
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 8,
          overflow = TextOverflow.Ellipsis,
        )
      }

      Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        IconButton(onClick = onEdit, modifier = Modifier.testTag("edit_script_${script.id}")) {
          Icon(Icons.Outlined.Edit, contentDescription = "Edit script", modifier = Modifier.size(18.dp))
        }
        IconButton(onClick = onDelete, modifier = Modifier.testTag("delete_script_${script.id}")) {
          Icon(
            Icons.Outlined.DeleteOutline,
            contentDescription = stringResource(R.string.cd_delete_script),
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(18.dp),
          )
        }
      }
    }
  }
}

@Composable
private fun ScriptEditorDialog(
  initial: ScriptEntry,
  onDismiss: () -> Unit,
  onSave: (ScriptEntry) -> Unit,
) {
  var name by remember(initial) { mutableStateOf(initial.name) }
  var repoRef by remember(initial) { mutableStateOf(initial.repoReference) }
  var trigger by remember(initial) { mutableStateOf(initial.triggerEvent) }
  var content by remember(initial) { mutableStateOf(initial.content) }

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(if (initial.id == 0L) "Add Script Reference" else "Edit Script Reference") },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
          value = name,
          onValueChange = { name = it },
          label = { Text("Script Name") },
          placeholder = { Text("watch_and_stage.sh") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().testTag("script_name_input"),
        )
        OutlinedTextField(
          value = repoRef,
          onValueChange = { repoRef = it },
          label = { Text("Repository Path") },
          singleLine = true,
          modifier = Modifier.fillMaxWidth().testTag("script_ref_input"),
        )
        Row(
          modifier = Modifier.horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          TRIGGER_OPTIONS.forEach { option ->
            FilterChip(
              selected = trigger == option,
              onClick = { trigger = option },
              label = { Text(option.removePrefix("on_").replace("_", " "), maxLines = 1) },
            )
          }
        }
        OutlinedTextField(
          value = content,
          onValueChange = { content = it },
          label = { Text("Script Body (reference only)") },
          minLines = 4,
          maxLines = 8,
          modifier = Modifier.fillMaxWidth().testTag("script_content_input"),
        )
      }
    },
    confirmButton = {
      Button(
        onClick = {
          onSave(
            initial.copy(
              name = name.trim().ifBlank { "custom_script.sh" },
              repoReference = repoRef.trim(),
              triggerEvent = trigger,
              content = content,
            )
          )
        },
        modifier = Modifier.testTag("save_script_dialog_button"),
      ) {
        Text("Save")
      }
    },
    dismissButton = {
      TextButton(onClick = onDismiss) { Text("Cancel") }
    },
  )
}
