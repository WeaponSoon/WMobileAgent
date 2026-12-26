package com.wmobile.agent.domain

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubagentPresetRulesTest {
    @Test
    fun defaultPresetIsUndeletableIdentityWithEditableConfig() {
        val created = SubagentPresetRules.defaultPreset(now = 100L)
        assertEquals(SubagentPresetRules.DEFAULT_ID, created.id)
        assertEquals("Default", created.name)
        assertEquals("", created.description)
        assertNull(created.modelId)
        assertNull(created.reasoningLevel)
        assertEquals("", created.systemPrompt)
        assertEquals(100L, created.createdAt)
        assertEquals(100L, created.updatedAt)

        val edited = SubagentPresetRules.normalize(
            created.copy(
                name = "Renamed",
                description = "  reviewer  ",
                modelId = "  model-a  ",
                reasoningLevel = "  high ",
                systemPrompt = "  be careful  ",
            ),
            now = 200L,
        )
        assertEquals(SubagentPresetRules.DEFAULT_ID, edited.id)
        assertEquals("Default", edited.name)
        assertEquals("reviewer", edited.description)
        assertEquals("model-a", edited.modelId)
        assertEquals("high", edited.reasoningLevel)
        assertEquals("be careful", edited.systemPrompt)
        assertEquals(100L, edited.createdAt)
        assertEquals(200L, edited.updatedAt)
        assertNull(SubagentPresetRules.validate(edited, emptyList()))
    }

    @Test
    fun normalizeClearsBlankOptionalFieldsAndFillsMissingCreatedAt() {
        val normalized = SubagentPresetRules.normalize(
            SubagentPreset(
                id = "p1",
                name = "  Reviewer ",
                description = "   ",
                modelId = "  ",
                reasoningLevel = "",
                systemPrompt = "   ",
                createdAt = 0L,
                updatedAt = 0L,
            ),
            now = 500L,
        )
        assertEquals("Reviewer", normalized.name)
        assertEquals("", normalized.description)
        assertNull(normalized.modelId)
        assertNull(normalized.reasoningLevel)
        assertEquals("", normalized.systemPrompt)
        assertEquals(500L, normalized.createdAt)
        assertEquals(500L, normalized.updatedAt)
    }

    @Test
    fun validateRejectsBlankReservedAndDuplicateNames() {
        val existing = listOf(
            SubagentPresetRules.defaultPreset(now = 1L),
            SubagentPreset(id = "p1", name = "Reviewer", createdAt = 1L, updatedAt = 1L),
        )

        val blank = SubagentPreset(id = "p2", name = "   ", createdAt = 1L, updatedAt = 1L)
        assertNotNull(SubagentPresetRules.validate(blank, existing))

        val reserved = SubagentPreset(id = "p2", name = " default ", createdAt = 1L, updatedAt = 1L)
        assertNotNull(SubagentPresetRules.validate(reserved, existing))

        val duplicate = SubagentPreset(id = "p2", name = "reviewer", createdAt = 1L, updatedAt = 1L)
        val duplicateError = SubagentPresetRules.validate(duplicate, existing)
        assertNotNull(duplicateError)
        assertTrue(duplicateError!!.contains("已存在同名预设"))

        val selfEdit = existing[1].copy(name = "reviewer")
        assertNull(SubagentPresetRules.validate(selfEdit, existing))
    }

    @Test
    fun validateRejectsOverlongFields() {
        val base = SubagentPreset(id = "p1", name = "Ok", createdAt = 1L, updatedAt = 1L)
        assertNotNull(
            SubagentPresetRules.validate(
                base.copy(name = "a".repeat(SubagentPresetRules.MAX_NAME_LENGTH + 1)),
                emptyList(),
            )
        )
        assertNotNull(
            SubagentPresetRules.validate(
                base.copy(description = "a".repeat(SubagentPresetRules.MAX_DESCRIPTION_LENGTH + 1)),
                emptyList(),
            )
        )
        assertNotNull(
            SubagentPresetRules.validate(
                base.copy(systemPrompt = "a".repeat(SubagentPresetRules.MAX_SYSTEM_PROMPT_LENGTH + 1)),
                emptyList(),
            )
        )
        assertNull(SubagentPresetRules.validate(base, emptyList()))
    }

    @Test
    fun defaultPresetCannotBeDeletedRuleIsEncodedById() {
        assertEquals("default", SubagentPresetRules.DEFAULT_ID)
        assertEquals("Default", SubagentPresetRules.DEFAULT_NAME)
    }
}
