package com.wmobile.agent.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionHistoryPolicyTest {

    private fun message(
        id: Long,
        role: MessageRole,
        content: String = "",
        attachments: List<Attachment> = emptyList(),
    ) = Message(
        id = id,
        sessionId = "session-1",
        role = role,
        content = content,
        attachments = attachments,
    )

    @Test
    fun branchPrefixIncludesSelectedAndExcludesLaterMessages() {
        val messages = listOf(
            message(1, MessageRole.USER, "hello"),
            message(2, MessageRole.ASSISTANT, "hi"),
            message(3, MessageRole.USER, "next"),
        )

        val prefix = SessionHistoryPolicy.branchPrefix(messages, 2)
        assertEquals(listOf(1L, 2L), prefix?.map { it.id })
        assertEquals(listOf(1L, 2L, 3L), SessionHistoryPolicy.branchPrefix(messages, 3)?.map { it.id })
        assertEquals(listOf(1L), SessionHistoryPolicy.branchPrefix(messages, 1)?.map { it.id })
        assertNull(SessionHistoryPolicy.branchPrefix(messages, 99))
        assertNull(SessionHistoryPolicy.branchPrefix(emptyList(), 1))
    }

    @Test
    fun latestSummaryIndexAndIdUseLastSummary() {
        val messages = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.SUMMARY, "s1"),
            message(3, MessageRole.USER, "u2"),
            message(4, MessageRole.ASSISTANT, "a2"),
            message(5, MessageRole.SUMMARY, "s2"),
            message(6, MessageRole.USER, "u3"),
        )

        assertEquals(4, SessionHistoryPolicy.latestSummaryIndex(messages))
        assertEquals(5L, SessionHistoryPolicy.latestSummaryId(messages))

        val noSummary = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.ASSISTANT, "a1"),
        )
        assertNull(SessionHistoryPolicy.latestSummaryIndex(noSummary))
        assertNull(SessionHistoryPolicy.latestSummaryId(noSummary))
        assertNull(SessionHistoryPolicy.latestSummaryIndex(emptyList()))
        assertNull(SessionHistoryPolicy.latestSummaryId(emptyList()))
    }

    @Test
    fun branchContextStartFollowsSummariesInsidePrefix() {
        val messages = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.ASSISTANT, "a1"),
            message(3, MessageRole.SUMMARY, "s1"),
            message(4, MessageRole.USER, "u2"),
            message(5, MessageRole.ASSISTANT, "a2"),
            message(6, MessageRole.SUMMARY, "s2"),
            message(7, MessageRole.USER, "u3"),
            message(8, MessageRole.ASSISTANT, "a3"),
        )

        fun branchStart(throughId: Long): Long? {
            val prefix = SessionHistoryPolicy.branchPrefix(messages, throughId)!!
            val index = SessionHistoryPolicy.latestSummaryIndex(prefix) ?: return null
            return prefix[index].id
        }

        // 无摘要的前缀
        assertNull(branchStart(2))
        // 分支点位于当前摘要之前：回退到更早的摘要或无压缩边界
        assertNull(branchStart(1))
        // 分支包含第一个摘要
        assertEquals(3L, branchStart(3))
        assertEquals(3L, branchStart(4))
        assertEquals(3L, branchStart(5))
        // 分支包含第二个摘要：取前缀内最后一条摘要
        assertEquals(6L, branchStart(6))
        assertEquals(6L, branchStart(7))
        assertEquals(6L, branchStart(8))
        // latestSummaryId 与索引结果一致
        val prefixAfterSecond = SessionHistoryPolicy.branchPrefix(messages, 8)!!
        assertEquals(6L, SessionHistoryPolicy.latestSummaryId(prefixAfterSecond))
    }

    @Test
    fun editContextStartFallsBackToSurvivingSummaryOrNull() {
        val messages = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.ASSISTANT, "a1"),
            message(3, MessageRole.SUMMARY, "s1"),
            message(4, MessageRole.USER, "u2"),
            message(5, MessageRole.ASSISTANT, "a2"),
            message(6, MessageRole.SUMMARY, "s2"),
            message(7, MessageRole.USER, "u3"),
            message(8, MessageRole.ASSISTANT, "a3"),
        )

        fun editStart(editedMessageId: Long): Long? {
            val remaining = messages.filter { it.id < editedMessageId }
            return SessionHistoryPolicy.latestSummaryId(remaining)
        }

        // 修改摘要前的用户消息：摘要也被删除，无压缩边界
        assertNull(editStart(1))
        assertNull(editStart(2))
        // 修改摘要后的用户消息：保留当前摘要
        assertEquals(3L, editStart(4))
        assertEquals(3L, editStart(5))
        // 修改第二个摘要后的用户消息：保留最新摘要
        assertEquals(6L, editStart(7))
        assertEquals(6L, editStart(8))
        // 修改恰好位于第二个摘要之前的消息：回退到第一个摘要
        assertEquals(3L, editStart(6))
    }

    @Test
    fun editableAndBranchableRoles() {
        val user = message(1, MessageRole.USER, "普通用户消息")
        assertFalse(SessionHistoryPolicy.isGeneratedUserMessage(user))
        assertTrue(SessionHistoryPolicy.isEditableUserMessage(user))
        assertFalse(SessionHistoryPolicy.canBranchFrom(user))

        val assistant = message(2, MessageRole.ASSISTANT, "助手回复")
        assertFalse(SessionHistoryPolicy.isGeneratedUserMessage(assistant))
        assertFalse(SessionHistoryPolicy.isEditableUserMessage(assistant))
        assertTrue(SessionHistoryPolicy.canBranchFrom(assistant))

        val toolCallStep = Message(
            id = 20,
            sessionId = "session-1",
            role = MessageRole.ASSISTANT,
            content = "正在读取文件",
            toolCalls = listOf(ToolCall(id = "call_1", name = "read_text", argumentsJson = "{}")),
        )
        assertFalse(SessionHistoryPolicy.canBranchFrom(toolCallStep))

        val streamingAssistant = Message(
            id = 21,
            sessionId = "session-1",
            role = MessageRole.ASSISTANT,
            content = "生成中",
            status = MessageStatus.STREAMING,
        )
        assertFalse(SessionHistoryPolicy.canBranchFrom(streamingAssistant))

        val errorAssistant = Message(
            id = 22,
            sessionId = "session-1",
            role = MessageRole.ASSISTANT,
            content = "失败",
            status = MessageStatus.ERROR,
        )
        assertFalse(SessionHistoryPolicy.canBranchFrom(errorAssistant))

        val systemReminderPseudoUser = message(
            3,
            MessageRole.USER,
            "  \n<system-reminder>\n工具读取的图片",
        )
        assertTrue(SessionHistoryPolicy.isGeneratedUserMessage(systemReminderPseudoUser))
        assertFalse(SessionHistoryPolicy.isEditableUserMessage(systemReminderPseudoUser))
        assertFalse(SessionHistoryPolicy.canBranchFrom(systemReminderPseudoUser))

        val backgroundNoticePseudoUser = message(
            4,
            MessageRole.USER,
            "【后台任务通知】（系统自动插入，非用户输入）\n任务ID：1",
        )
        assertTrue(SessionHistoryPolicy.isGeneratedUserMessage(backgroundNoticePseudoUser))
        assertFalse(SessionHistoryPolicy.isEditableUserMessage(backgroundNoticePseudoUser))
        assertFalse(SessionHistoryPolicy.canBranchFrom(backgroundNoticePseudoUser))

        listOf(
            message(5, MessageRole.SUMMARY, "摘要"),
            message(6, MessageRole.REMINDER, "提醒"),
            message(7, MessageRole.TOOL, "工具结果"),
            message(8, MessageRole.SYSTEM, "系统消息"),
        ).forEach { other ->
            assertFalse(SessionHistoryPolicy.isGeneratedUserMessage(other))
            assertFalse(SessionHistoryPolicy.isEditableUserMessage(other))
            assertFalse(SessionHistoryPolicy.canBranchFrom(other))
        }
    }

    @Test
    fun instructionHashesResetForBranchBoundaries() {
        val messages = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.REMINDER, "r1"),
            message(3, MessageRole.USER, "u2"),
            message(4, MessageRole.ASSISTANT, "a2"),
            message(5, MessageRole.REMINDER, "r2"),
            message(6, MessageRole.USER, "u3"),
        )

        // 最后一条 REMINDER(id=5) 在分支前缀之外
        assertTrue(SessionHistoryPolicy.shouldResetInstructionHashesForBranch(messages, 1))
        assertTrue(SessionHistoryPolicy.shouldResetInstructionHashesForBranch(messages, 4))
        // 分支前缀包含最后一条 REMINDER
        assertFalse(SessionHistoryPolicy.shouldResetInstructionHashesForBranch(messages, 5))
        assertFalse(SessionHistoryPolicy.shouldResetInstructionHashesForBranch(messages, 6))
        // 无 REMINDER 时不重置
        assertFalse(
            SessionHistoryPolicy.shouldResetInstructionHashesForBranch(
                listOf(message(1, MessageRole.USER, "u1")),
                1,
            ),
        )
    }

    @Test
    fun instructionHashesResetForEditBoundaries() {
        val messages = listOf(
            message(1, MessageRole.USER, "u1"),
            message(2, MessageRole.REMINDER, "r1"),
            message(3, MessageRole.USER, "u2"),
            message(4, MessageRole.ASSISTANT, "a2"),
            message(5, MessageRole.REMINDER, "r2"),
            message(6, MessageRole.USER, "u3"),
        )

        // 编辑目标在最后一条 REMINDER 之前或等于
        assertTrue(SessionHistoryPolicy.shouldResetInstructionHashesForEdit(messages, 1))
        assertTrue(SessionHistoryPolicy.shouldResetInstructionHashesForEdit(messages, 5))
        // 编辑目标在最后一条 REMINDER 之后
        assertFalse(SessionHistoryPolicy.shouldResetInstructionHashesForEdit(messages, 6))
        // 无 REMINDER 时不重置
        assertFalse(
            SessionHistoryPolicy.shouldResetInstructionHashesForEdit(
                listOf(message(1, MessageRole.USER, "u1")),
                1,
            ),
        )
    }

    @Test
    fun branchPointIsCompletedTurnFinalAssistantReply() {
        val messages = listOf(
            message(1, MessageRole.USER, "读取文件"),
            Message(
                id = 2,
                sessionId = "session-1",
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(ToolCall(id = "call_1", name = "read_text", argumentsJson = "{}")),
                status = MessageStatus.COMPLETE,
            ),
            message(3, MessageRole.TOOL, "文件内容").copy(toolCallId = "call_1", toolName = "read_text"),
            message(4, MessageRole.ASSISTANT, "文件内容如下……"),
            message(5, MessageRole.USER, "继续处理"),
            message(6, MessageRole.ASSISTANT, "处理完成"),
        )

        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[0]))
        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[1]))
        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[2]))
        assertTrue(SessionHistoryPolicy.canBranchFrom(messages[3]))
        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[4]))
        assertTrue(SessionHistoryPolicy.canBranchFrom(messages[5]))

        val prefix = SessionHistoryPolicy.branchPrefix(messages, 4)
        assertEquals(listOf(1L, 2L, 3L, 4L), prefix?.map { it.id })
    }

    @Test
    fun toolAttachmentReminderUserMessageIsNotBranchBoundary() {
        val messages = listOf(
            message(1, MessageRole.USER, "看看这张图"),
            Message(
                id = 2,
                sessionId = "session-1",
                role = MessageRole.ASSISTANT,
                content = "",
                toolCalls = listOf(ToolCall(id = "call_img", name = "read_image", argumentsJson = "{}")),
                status = MessageStatus.COMPLETE,
            ),
            message(3, MessageRole.TOOL, "图片已读取").copy(
                toolCallId = "call_img",
                toolName = "read_image",
            ),
            Message(
                id = 4,
                sessionId = "session-1",
                role = MessageRole.USER,
                content = "<system-reminder>\n以下图片由对应工具调用读取，已作为附件附在本消息中：\n- callId: call_img\n</system-reminder>",
                status = MessageStatus.COMPLETE,
            ),
            message(5, MessageRole.ASSISTANT, "图片里是一只猫"),
            message(6, MessageRole.USER, "继续"),
            message(7, MessageRole.ASSISTANT, "好的"),
        )

        // 图片提醒伪用户消息不是分支点，也不能作为普通用户消息编辑
        assertFalse(SessionHistoryPolicy.isEditableUserMessage(messages[3]))
        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[3]))
        // 工具调用步骤同样不是分支点
        assertFalse(SessionHistoryPolicy.canBranchFrom(messages[1]))
        // 图片提醒后的最终助手回复才是本轮分支点，其前缀包含工具调用、工具结果和图片提醒
        assertTrue(SessionHistoryPolicy.canBranchFrom(messages[4]))
        assertEquals(
            listOf(1L, 2L, 3L, 4L, 5L),
            SessionHistoryPolicy.branchPrefix(messages, 5)?.map { it.id },
        )
        // 下一轮最终助手回复同样是分支点
        assertTrue(SessionHistoryPolicy.canBranchFrom(messages[6]))
    }

    @Test
    fun branchTitleFormatsSourceTitle() {
        assertEquals("我的会话（分支）", SessionHistoryPolicy.branchTitle("我的会话"))
        assertEquals("我的会话（分支）", SessionHistoryPolicy.branchTitle("  我的会话  "))
        assertEquals("未命名会话（分支）", SessionHistoryPolicy.branchTitle(""))
        assertEquals("未命名会话（分支）", SessionHistoryPolicy.branchTitle("   "))
    }
}
