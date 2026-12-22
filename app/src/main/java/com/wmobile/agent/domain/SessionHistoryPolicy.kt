package com.wmobile.agent.domain

object SessionHistoryPolicy {
    private const val SYSTEM_REMINDER_PREFIX = "<system-reminder>"
    private const val BACKGROUND_TASK_PREFIX = "【后台任务通知】"

    fun isGeneratedUserMessage(message: Message): Boolean {
        if (message.role != MessageRole.USER) return false
        val trimmed = message.content.trimStart()
        return trimmed.startsWith(SYSTEM_REMINDER_PREFIX) ||
            trimmed.startsWith(BACKGROUND_TASK_PREFIX)
    }

    fun isEditableUserMessage(message: Message): Boolean =
        message.role == MessageRole.USER && !isGeneratedUserMessage(message)

    /**
     * 分支以完整的一轮对话为单位：只能从一轮结束时的最终助手回复分支，
     * 工具调用中间步骤、用户消息以及出错/流式中的回复都不作为分支点。
     */
    fun canBranchFrom(message: Message): Boolean =
        message.role == MessageRole.ASSISTANT &&
            message.status == MessageStatus.COMPLETE &&
            message.toolCalls.isEmpty()

    fun branchPrefix(messages: List<Message>, throughMessageId: Long): List<Message>? {
        val index = messages.indexOfFirst { it.id == throughMessageId }
        if (index < 0) return null
        return messages.take(index + 1)
    }

    fun latestSummaryIndex(messages: List<Message>): Int? {
        val index = messages.indexOfLast { it.role == MessageRole.SUMMARY }
        return if (index >= 0) index else null
    }

    fun latestSummaryId(messages: List<Message>): Long? =
        messages.filter { it.role == MessageRole.SUMMARY }.maxOfOrNull { it.id }

    fun shouldResetInstructionHashesForBranch(
        messages: List<Message>,
        throughMessageId: Long,
    ): Boolean {
        val lastReminder = messages.lastOrNull { it.role == MessageRole.REMINDER } ?: return false
        return lastReminder.id > throughMessageId
    }

    fun shouldResetInstructionHashesForEdit(
        messages: List<Message>,
        editedMessageId: Long,
    ): Boolean {
        val lastReminder = messages.lastOrNull { it.role == MessageRole.REMINDER } ?: return false
        return lastReminder.id >= editedMessageId
    }

    fun branchTitle(sourceTitle: String): String {
        val base = sourceTitle.trim().ifEmpty { "未命名会话" }
        return "$base（分支）"
    }
}
