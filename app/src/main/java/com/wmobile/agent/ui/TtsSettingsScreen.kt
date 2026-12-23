package com.wmobile.agent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.wmobile.agent.tts.TtsModelCatalog
import com.wmobile.agent.tts.TtsModelState
import com.wmobile.agent.tts.TtsOwnerKeys
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TtsSettingsScreen(
    viewModel: AgentViewModel,
    onBack: () -> Unit,
) {
    val autoRead by viewModel.ttsAutoReadAnswers.collectAsStateWithLifecycle()
    val modelState by viewModel.ttsModelState.collectAsStateWithLifecycle()
    val playbackState by viewModel.ttsPlaybackState.collectAsStateWithLifecycle()
    var showDeleteConfirm by rememberSaveable { mutableStateOf(false) }

    BackHandler(onBack = onBack)

    val previewPlaying = playbackState.active &&
        playbackState.ownerKey == TtsOwnerKeys.settings()

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("语音朗读") },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "自动朗读助手回答",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "开启后，新完成的最终助手回复将自动朗读；默认关闭。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Switch(
                        checked = autoRead,
                        onCheckedChange = { viewModel.setTtsAutoReadAnswers(it) },
                    )
                }
            }

            Surface(
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Default.VolumeUp,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "本地语音模型",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = modelStatusText(modelState),
                                style = MaterialTheme.typography.bodySmall,
                                color = when {
                                    modelState.error != null -> MaterialTheme.colorScheme.error
                                    modelState.installed -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        if (modelState.deleting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }

                    if (modelState.downloading) {
                        LinearProgressIndicator(
                            progress = { modelState.progress },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "${formatTtsBytes(modelState.downloadedBytes)} / ${formatTtsBytes(modelState.totalBytes)} · ${(modelState.progress * 100f).roundToInt()}%",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        modelState.currentFile?.let { file ->
                            Text(
                                text = "正在下载：$file",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    } else if (!modelState.installed && modelState.downloadedBytes > 0 && modelState.error == null) {
                        Text(
                            text = "已缓存 ${formatTtsBytes(modelState.downloadedBytes)}，可继续下载。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    modelState.error?.let { error ->
                        Text(
                            text = "下载失败：$error",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        when {
                            modelState.downloading -> {
                                OutlinedButton(onClick = { viewModel.cancelTtsModelDownload() }) {
                                    Text("取消下载")
                                }
                            }

                            modelState.deleting -> Unit

                            modelState.installed -> {
                                OutlinedButton(onClick = { showDeleteConfirm = true }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("删除模型")
                                }
                            }

                            else -> {
                                Button(onClick = { viewModel.downloadTtsModel() }) {
                                    Icon(
                                        Icons.Default.Download,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (modelState.error != null || modelState.downloadedBytes > 0) {
                                            "重试下载"
                                        } else {
                                            "下载模型"
                                        },
                                    )
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    Button(
                        onClick = {
                            if (previewPlaying) {
                                viewModel.stopTts()
                            } else {
                                val preview = "你好，这是语音朗读测试。"
                                viewModel.speakTts(
                                    ownerKey = TtsOwnerKeys.settings(),
                                    title = "试听",
                                    text = preview,
                                    startOffset = 0,
                                    endOffset = preview.length,
                                    markdown = false,
                                )
                            }
                        },
                        enabled = !modelState.deleting,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(
                            imageVector = if (previewPlaying) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(if (previewPlaying) "停止试听" else "试听")
                    }
                    Text(
                        text = if (modelState.installed) {
                            "试听将使用本地模型；若模型加载失败会自动回退系统 TTS。"
                        } else {
                            "试听将使用系统 TTS（本地模型未下载）。"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = "说明",
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                text = buildString {
                    appendLine("• 应用仅内置 sherpa-onnx 2.0.4 框架，不包含约 ${formatTtsBytes(TtsModelCatalog.totalBytes)} 的本地语音模型，模型由用户在此页面按需下载。")
                    appendLine("• 模型未下载或加载失败时，会自动回退到 Android 系统 TTS，并在失败时提示一次。")
                    appendLine("• 下载优先使用 hf-mirror.com，失败时自动切换 huggingface.co；中断后重试支持断点续传，取消下载会清理临时文件。")
                    appendLine("• 模型 ${TtsModelCatalog.MODEL_REPO} 来自 Hugging Face，MeloTTS 采用 MIT 许可；sherpa-onnx 采用 Apache-2.0 许可，许可文件已内置于 assets/licenses。")
                }.trim(),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除语音模型") },
            text = {
                Text("将停止当前朗读并删除本地语音模型文件（约 ${formatTtsBytes(TtsModelCatalog.totalBytes)}）。之后可重新下载。")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        viewModel.deleteTtsModel()
                    },
                ) {
                    Text("删除")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("取消")
                }
            },
        )
    }
}

private fun modelStatusText(state: TtsModelState): String = when {
    state.deleting -> "正在删除…"
    state.downloading -> "正在下载 ${(state.progress * 100f).roundToInt()}%"
    state.installed -> "已下载 · 本地模型可用"
    else -> "未下载 · 将使用系统 TTS 回退"
}

internal fun formatTtsBytes(bytes: Long): String = when {
    bytes >= 1_000_000L -> String.format(Locale.US, "%.1f MB", bytes / 1_000_000.0)
    bytes >= 1_000L -> String.format(Locale.US, "%.1f KB", bytes / 1_000.0)
    else -> "$bytes B"
}
