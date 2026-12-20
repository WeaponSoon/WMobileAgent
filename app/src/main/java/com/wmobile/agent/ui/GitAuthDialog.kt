package com.wmobile.agent.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.wmobile.agent.domain.GitAuthDecision
import com.wmobile.agent.domain.GitAuthReason
import com.wmobile.agent.domain.GitAuthRequest
import com.wmobile.agent.domain.GitAuthScope
import com.wmobile.agent.domain.GitAuthSource

@Composable
internal fun GitAuthDialog(
    request: GitAuthRequest,
    sessionTitle: String?,
    pendingCount: Int,
    onSubmit: (GitAuthDecision) -> Unit,
    onCancel: () -> Unit,
) {
    val existing = request.existingCredential
    val canUseSaved = request.reason == GitAuthReason.CONFIRM_SAVED_CREDENTIAL && existing != null
    val forcedUpdate = request.reason == GitAuthReason.SAVED_CREDENTIAL_REJECTED && existing != null
    var inputMode by remember(request.id) { mutableStateOf(!canUseSaved) }
    var username by remember(request.id) {
        mutableStateOf(request.usernameHint ?: existing?.username.orEmpty())
    }
    var secret by remember(request.id) { mutableStateOf("") }
    var showSecret by remember(request.id) { mutableStateOf(false) }
    var remember by remember(request.id) { mutableStateOf(false) }
    var allowAiAutoUse by remember(request.id) {
        mutableStateOf(request.source == GitAuthSource.AI_TOOL && existing?.allowAiAutoUse == true)
    }
    var scope by remember(request.id) { mutableStateOf(GitAuthScope.ONCE) }
    var validationError by remember(request.id) { mutableStateOf<String?>(null) }

    val showRememberRow = request.allowRemember && !forcedUpdate
    val willPersist = request.allowRemember && (forcedUpdate || remember)
    val title = when {
        canUseSaved && !inputMode -> "AI 请求使用已保存的 Git 凭据"
        request.reason == GitAuthReason.SAVED_CREDENTIAL_REJECTED -> "Git 凭据被拒绝"
        else -> "需要 Git 身份验证"
    }

    fun submit() {
        if (!inputMode) {
            onSubmit(GitAuthDecision.UseSaved(scope))
            return
        }
        val cleanUsername = username.trim()
        val cleanSecret = secret.trim()
        if (cleanUsername.isEmpty()) {
            validationError = "请输入用户名"
            return
        }
        if (cleanSecret.isEmpty()) {
            validationError = "请输入密码或访问令牌"
            return
        }
        validationError = null
        onSubmit(
            GitAuthDecision.Provided(
                username = cleanUsername,
                secret = cleanSecret,
                remember = willPersist && !forcedUpdate,
                allowAiAutoUse = request.source == GitAuthSource.AI_TOOL &&
                    request.allowRemember &&
                    willPersist &&
                    allowAiAutoUse,
            )
        )
    }

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 520.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = buildString {
                                append(request.sourceLabel)
                                if (request.source == GitAuthSource.AI_TOOL) {
                                    append(" · ")
                                    append(sessionTitle?.takeIf { it.isNotBlank() } ?: "当前会话")
                                }
                            },
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "操作：${request.operationLabel}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Text(
                            text = "远程：${request.remoteDisplay}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        request.repoPath?.takeIf { it.isNotBlank() }?.let { path ->
                            Text(
                                text = "位置：$path",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (request.source == GitAuthSource.AI_TOOL) {
                    Text(
                        text = "AI 看不到你输入的用户名或密码/令牌，凭据只用于当前 Git 命令。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (request.httpWarning) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "当前为明文 HTTP 连接：凭据会以明文传输，仅建议用于可信局域网或本机，且不会保存到凭据库。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                request.failureMessage?.takeIf { it.isNotBlank() }?.let { message ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                request.providerHint?.takeIf { it.isNotBlank() }?.let { hint ->
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (!inputMode && existing != null) {
                    Text(
                        text = "使用已保存凭据：${existing.username}（${existing.displayOrigin}）",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "选择 AI 授权范围",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    GitAuthScope.entries.forEach { option ->
                        val label = when (option) {
                            GitAuthScope.ONCE -> "仅本次"
                            GitAuthScope.SESSION -> "本会话内此站点"
                            GitAuthScope.ALWAYS -> "始终允许 AI 使用此凭据"
                        }
                        val detail = when (option) {
                            GitAuthScope.ONCE -> "本次操作完成后，下次仍会询问"
                            GitAuthScope.SESSION -> "同一会话的后续 Git 操作自动使用"
                            GitAuthScope.ALWAYS -> "写入设置，可在“设置→Git 凭据”中关闭"
                        }
                        val selected = scope == option
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { scope = option }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = selected,
                                onClick = { scope = option },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(label, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    detail,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    TextButton(
                        onClick = {
                            inputMode = true
                            username = existing.username
                            secret = ""
                            validationError = null
                        },
                    ) {
                        Text("改用其他账号或更新凭据")
                    }
                }

                if (inputMode) {
                    if (forcedUpdate) {
                        Text(
                            text = "已保存的凭据被拒绝，请输入新的访问令牌；保存后将更新账号 ${existing.username} 的凭据。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    OutlinedTextField(
                        value = username,
                        onValueChange = {
                            username = it
                            validationError = null
                        },
                        label = { Text("用户名") },
                        placeholder = { Text("例如 GitHub 用户名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = secret,
                        onValueChange = {
                            secret = it
                            validationError = null
                        },
                        label = { Text("密码 / 访问令牌") },
                        singleLine = true,
                        visualTransformation = if (showSecret) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        trailingIcon = {
                            IconButton(onClick = { showSecret = !showSecret }) {
                                Icon(
                                    imageVector = if (showSecret) {
                                        Icons.Default.VisibilityOff
                                    } else {
                                        Icons.Default.Visibility
                                    },
                                    contentDescription = if (showSecret) "隐藏令牌" else "显示令牌",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (forcedUpdate) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = true, onCheckedChange = null, enabled = false)
                            Text(
                                text = "更新已保存的凭据（账号 ${existing.username}）",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else if (showRememberRow) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { remember = !remember },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = remember,
                                onCheckedChange = { remember = it },
                            )
                            Text(
                                text = "记住此凭据（加密保存）",
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Text(
                            text = "HTTP 明文连接不保存凭据，仅用于本次操作。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (request.source == GitAuthSource.AI_TOOL && request.allowRemember && willPersist) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { allowAiAutoUse = !allowAiAutoUse },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = allowAiAutoUse,
                                onCheckedChange = { allowAiAutoUse = it },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "允许 AI 自动使用此凭据",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                Text(
                                    text = "不勾选时，AI 每次使用已保存凭据前仍会请求确认",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (canUseSaved) {
                        TextButton(
                            onClick = {
                                inputMode = false
                                validationError = null
                            },
                        ) {
                            Text("返回使用已保存凭据")
                        }
                    }
                    validationError?.let { error ->
                        Text(
                            text = error,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }

                if (pendingCount > 1) {
                    Text(
                        text = "还有 ${pendingCount - 1} 个 Git 鉴权请求等待处理",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.height(2.dp))
            }
        },
        confirmButton = {
            Button(onClick = { submit() }) {
                Text(
                    when {
                        !inputMode -> "授权并继续"
                        forcedUpdate -> "更新并重试"
                        else -> "授权并重试"
                    }
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) {
                Text("取消")
            }
        },
    )
}
