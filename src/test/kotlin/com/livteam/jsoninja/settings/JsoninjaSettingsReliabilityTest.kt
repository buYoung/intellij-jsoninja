package com.livteam.jsoninja.settings

import com.intellij.openapi.components.service
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.actions.ShowJsonDiffAction
import com.livteam.jsoninja.icons.JsoninjaIcons
import com.livteam.jsoninja.model.JsonDiffDisplayMode
import com.livteam.jsoninja.model.JsonIconPack
import com.livteam.jsoninja.model.JsonQueryType
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JSpinner
import javax.swing.SpinnerNumberModel

class JsoninjaSettingsReliabilityTest : BasePlatformTestCase() {
    fun testEmptyProjectDoesNotConsumeMigrationAndAbsentLegacyDiffOptionKeepsDefault() {
        val settings = JsoninjaSettingsData()
        assertFalse(settings.migrateFrom(JsoninjaLegacyProjectSettingsState()))
        assertFalse(settings.hasMigratedProjectSettings)
        val legacy = JsoninjaLegacyProjectSettingsState().apply { indentSize = 4 }
        assertTrue(settings.migrateFrom(legacy))
        assertEquals(4, settings.indentSize)
        assertTrue(settings.diffSortKeys)
        legacy.indentSize = 8
        assertFalse(settings.migrateFrom(legacy))
        assertEquals(4, settings.indentSize)
    }

    fun testExplicitLegacyFalseIsPreservedButExistingApplicationSettingsWin() {
        val legacy = JsoninjaLegacyProjectSettingsState().apply { diffSortKeys = false }
        val settings = JsoninjaSettingsData()
        assertTrue(settings.migrateFrom(legacy))
        assertFalse(settings.diffSortKeys)
        val customized = JsoninjaSettingsData(sortKeys = true)
        assertFalse(customized.migrateFrom(legacy))
        assertTrue(customized.sortKeys)
        assertTrue(customized.diffSortKeys)
        assertFalse(JsoninjaSettingsData(hasMigratedProjectSettings = true).migrateFrom(legacy))
    }

    fun testStaleFormAppliesOnlyEditedFieldsAndKeepsExternallySelectedStore() = withStores { settings, synced, local ->
        synced.diffDisplayMode = "UNKNOWN"
        val configurable = JsoninjaSettingsConfigurable(project)
        try {
            val panel = configurable.createComponent()
            configurable.reset()
            val mode = UIUtil.findComponentsOfType(panel, JComboBox::class.java)
                .single { it.selectedItem is JsonDiffDisplayMode }
            assertEquals(ShowJsonDiffAction.getDefaultDisplayMode(project), mode.selectedItem)
            val indent = UIUtil.findComponentsOfType(panel, JSpinner::class.java)
                .single { (it.model as SpinnerNumberModel).minimum == 0 }
            indent.value = 6
            JsoninjaSettingsState.setSettingsSyncEnabled(project, false)
            settings.jsonQueryType = JsonQueryType.JACKSON_JQ.name
            settings.typeToJsonOutputCount = 5
            configurable.apply()
            assertFalse(JsoninjaSettingsState.isSettingsSyncEnabled())
            assertEquals(6, local.indentSize)
            assertEquals(2, synced.indentSize)
            assertEquals(JsonQueryType.JACKSON_JQ.name, local.jsonQueryType)
            assertEquals(5, local.typeToJsonOutputCount)
            assertEquals("UNKNOWN", local.diffDisplayMode)
            assertFalse(configurable.isModified)
        } finally {
            configurable.disposeUIResources()
        }
    }

    fun testSyncConflictCancelKeepsDraftAndBothStoresThenUseSavedKeepsDestination() = withStores { _, synced, local ->
        synced.indentSize = 4
        local.indentSize = 8
        var prompts = 0
        TestDialogManager.setTestDialog({ if (++prompts == 1) Messages.CANCEL else Messages.NO }, testRootDisposable)
        val configurable = JsoninjaSettingsConfigurable(project)
        try {
            val panel = configurable.createComponent()
            configurable.reset()
            val syncBox = UIUtil.findComponentsOfType(panel, JCheckBox::class.java)
                .single { it.text == LocalizationBundle.message("settings.sync.enabled.label") }
            syncBox.isSelected = false
            try {
                configurable.apply()
                fail("Cancelling must keep the settings dialog open")
            } catch (_: ConfigurationException) {
                assertTrue(configurable.isModified)
                assertFalse(syncBox.isSelected)
            }
            assertTrue(JsoninjaSettingsState.isSettingsSyncEnabled())
            assertEquals(4, synced.indentSize)
            assertEquals(8, local.indentSize)
            configurable.apply()
            assertEquals(2, prompts)
            assertFalse(JsoninjaSettingsState.isSettingsSyncEnabled())
            assertEquals(8, JsoninjaSettingsState.getInstance(project).indentSize)
            assertFalse(configurable.isModified)
        } finally {
            configurable.disposeUIResources()
        }
    }

    fun testDefaultAndMatchingDestinationsNeedNoPromptAndTogglePreservesCurrentValues() = withStores { settings, synced, local ->
        synced.indentSize = 4
        synced.typeToJsonOutputCount = 3
        assertTrue(settings.applySettings(false, {}) { error("Empty destination") })
        assertTrue(synced.hasSameValues(local))
        synced.hasMigratedProjectSettings = false
        assertTrue(settings.applySettings(true, {}) { error("Only migration metadata differs") })
        local.indentSize = 8
        assertTrue(settings.applySettings(false, { sortKeys = true }) { SyncConflictChoice.USE_CURRENT })
        assertTrue(local.sortKeys)
        assertFalse(synced.sortKeys)
        assertEquals(4, local.indentSize)
        assertEquals(3, local.typeToJsonOutputCount)
        JsoninjaSettingsState.setSettingsSyncEnabled(project, true)
        assertTrue(synced.sortKeys)
    }

    fun testApplyUsesMigrationLockButReleasesItBeforeNotifying() = withStores { settings, synced, _ ->
        synced.hasMigratedProjectSettings = false
        project.messageBus.connect(testRootDisposable).subscribe(JsoninjaSettingsListener.TOPIC, object : JsoninjaSettingsListener {
            override fun onSettingsChanged(settings: JsoninjaSettingsState) {
                assertFalse(Thread.holdsLock(settings))
            }
        })
        assertTrue(settings.applySettings(null, {
            assertTrue(Thread.holdsLock(settings))
            indentSize = 6
        }) { error("No store change") })
        assertFalse(synced.migrateFrom(JsoninjaLegacyProjectSettingsState().apply { indentSize = 4 }))
        assertEquals(6, synced.indentSize)
    }

    fun testMigrationDuringUnlockedPromptInvalidatesSwitch() = withStores { settings, synced, local ->
        val legacy = project.service<JsoninjaLegacyProjectSettingsState>()
        val previousIndent = legacy.indentSize
        try {
            synced.hasMigratedProjectSettings = false
            local.indentSize = 8
            legacy.indentSize = 4
            assertFalse(settings.applySettings(false, { sortKeys = true }) {
                assertFalse(Thread.holdsLock(settings))
                JsoninjaSettingsState.getInstance(project)
                SyncConflictChoice.USE_CURRENT
            })
            assertTrue(JsoninjaSettingsState.isSettingsSyncEnabled())
            assertEquals(4, synced.indentSize)
            assertEquals(8, local.indentSize)
            assertFalse(local.sortKeys)
        } finally {
            legacy.indentSize = previousIndent
        }
    }

    fun testStoreChangeWhilePromptIsOpenDoesNotOverwriteNewValues() = withStores { settings, synced, local ->
        local.indentSize = 8
        assertFalse(settings.applySettings(false, { sortKeys = true }) {
            local.indentSize = 12
            SyncConflictChoice.USE_CURRENT
        })
        assertEquals(12, local.indentSize)
        assertFalse(synced.sortKeys)
        assertTrue(JsoninjaSettingsState.isSettingsSyncEnabled())
    }

    fun testOldIconPacksDistinguishGenerateFromConversion() = withStores { settings, _, _ ->
        for (pack in listOf(JsonIconPack.VERSION_1, JsonIconPack.VERSION_2)) {
            settings.iconPack = pack.name
            assertNotSame(JsoninjaIcons.getGenerateIcon(project), JsoninjaIcons.getConvertTypeIcon(project))
            assertNotSame(JsoninjaIcons.getJsonToTypeIcon(project), JsoninjaIcons.getTypeToJsonIcon(project))
        }
    }

    private fun withStores(block: (JsoninjaSettingsState, JsoninjaSettingsData, JsoninjaSettingsData) -> Unit) {
        val synced = service<JsoninjaSyncedSettingsState>().settings
        val local = service<JsoninjaLocalSettingsState>().settings
        val preference = JsoninjaSettingsSyncPreferenceState.getInstance()
        val originalSynced = synced.copy()
        val originalLocal = local.copy()
        val originalSync = preference.isSettingsSyncEnabled
        try {
            synced.copySettingsFrom(JsoninjaSettingsData(hasMigratedProjectSettings = true))
            local.copySettingsFrom(JsoninjaSettingsData())
            preference.isSettingsSyncEnabled = true
            block(JsoninjaSettingsState.getInstance(project), synced, local)
        } finally {
            synced.copySettingsFrom(originalSynced)
            local.copySettingsFrom(originalLocal)
            preference.isSettingsSyncEnabled = originalSync
        }
    }
}
