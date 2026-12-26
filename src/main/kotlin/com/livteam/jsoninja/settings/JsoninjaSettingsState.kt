package com.livteam.jsoninja.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.SettingsCategory
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.livteam.jsoninja.model.JsonDiffDisplayMode
import com.livteam.jsoninja.model.JsonFormatState
import com.livteam.jsoninja.model.JsonIconPack
import com.livteam.jsoninja.model.JsonQueryType
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.ui.dialog.generateJson.model.SchemaPropertyGenerationMode

@Service(Service.Level.APP)
class JsoninjaSettingsState {

    @set:Synchronized
    var indentSize: Int
        get() = activeSettings().indentSize
        set(value) {
            activeSettings().indentSize = value
        }

    @set:Synchronized
    var sortKeys: Boolean
        get() = activeSettings().sortKeys
        set(value) {
            activeSettings().sortKeys = value
        }

    @set:Synchronized
    var jsonFormatState: String
        get() = activeSettings().jsonFormatState
        set(value) {
            activeSettings().jsonFormatState = value
        }

    @set:Synchronized
    var iconPack: String
        get() = activeSettings().iconPack
        set(value) {
            activeSettings().iconPack = value
        }

    @set:Synchronized
    var pasteFormatState: String
        get() = activeSettings().pasteFormatState
        set(value) {
            activeSettings().pasteFormatState = value
        }

    @set:Synchronized
    var diffDisplayMode: String
        get() = activeSettings().diffDisplayMode
        set(value) {
            activeSettings().diffDisplayMode = value
        }

    @set:Synchronized
    var diffSortKeys: Boolean
        get() = activeSettings().diffSortKeys
        set(value) {
            activeSettings().diffSortKeys = value
        }

    @set:Synchronized
    var jsonQueryType: String
        get() = activeSettings().jsonQueryType
        set(value) {
            activeSettings().jsonQueryType = value
        }

    @set:Synchronized
    var jsonToTypeLastLanguage: String
        get() = activeSettings().jsonToTypeLastLanguage
        set(value) {
            activeSettings().jsonToTypeLastLanguage = value
        }

    @set:Synchronized
    var jsonToTypeDefaultNaming: String
        get() = activeSettings().jsonToTypeDefaultNaming
        set(value) {
            activeSettings().jsonToTypeDefaultNaming = value
        }

    @set:Synchronized
    var jsonToTypeNullableByDefault: Boolean
        get() = activeSettings().jsonToTypeNullableByDefault
        set(value) {
            activeSettings().jsonToTypeNullableByDefault = value
        }

    @set:Synchronized
    var jsonToTypeAnnotationStyle: String
        get() = activeSettings().jsonToTypeAnnotationStyle
        set(value) {
            activeSettings().jsonToTypeAnnotationStyle = value
        }

    @set:Synchronized
    var jsonToTypeUsesExperimentalGoUnionTypes: Boolean
        get() = activeSettings().jsonToTypeUsesExperimentalGoUnionTypes
        set(value) {
            activeSettings().jsonToTypeUsesExperimentalGoUnionTypes = value
        }

    @set:Synchronized
    var typeToJsonLastLanguage: String
        get() = activeSettings().typeToJsonLastLanguage
        set(value) {
            activeSettings().typeToJsonLastLanguage = value
        }

    @set:Synchronized
    var typeToJsonFieldsMode: String
        get() = activeSettings().typeToJsonFieldsMode
        set(value) {
            activeSettings().typeToJsonFieldsMode = value
        }

    @set:Synchronized
    var typeToJsonIncludesNullableFieldWithNullValue: Boolean
        get() = activeSettings().typeToJsonIncludesNullableFieldWithNullValue
        set(value) {
            activeSettings().typeToJsonIncludesNullableFieldWithNullValue = value
        }

    @set:Synchronized
    var typeToJsonUsesRealisticSampleData: Boolean
        get() = activeSettings().typeToJsonUsesRealisticSampleData
        set(value) {
            activeSettings().typeToJsonUsesRealisticSampleData = value
        }

    @set:Synchronized
    var typeToJsonOutputCount: Int
        get() = activeSettings().typeToJsonOutputCount
        set(value) {
            activeSettings().typeToJsonOutputCount = value
        }

    @set:Synchronized
    var typeToJsonFormatState: String
        get() = activeSettings().typeToJsonFormatState
        set(value) {
            activeSettings().typeToJsonFormatState = value
        }

    @set:Synchronized
    var largeFileThresholdMB: Int
        get() = activeSettings().largeFileThresholdMB
        set(value) {
            activeSettings().largeFileThresholdMB = value
        }

    @set:Synchronized
    var showLargeFileWarning: Boolean
        get() = activeSettings().showLargeFileWarning
        set(value) {
            activeSettings().showLargeFileWarning = value
        }

    @Synchronized
    internal fun snapshot(): JsoninjaSettingsData = activeSettings().copy()

    private fun activeSettings(): JsoninjaSettingsData = settingsFor(isSettingsSyncEnabled())

    private fun settingsFor(syncEnabled: Boolean): JsoninjaSettingsData {
        val application = ApplicationManager.getApplication()
        return if (syncEnabled) {
            application.service<JsoninjaSyncedSettingsState>().settings
        } else {
            application.service<JsoninjaLocalSettingsState>().settings
        }
    }

    private fun migrateFromLegacyProjectSettings(project: Project) {
        if (synchronized(this) { activeSettings().hasMigratedProjectSettings }) return
        val legacySettings = project.service<JsoninjaLegacyProjectSettingsState>()
        val migrated = synchronized(this) { activeSettings().migrateFrom(legacySettings) }
        // An action update can discover a legacy project on a background thread.
        if (migrated) notifySettingsChangedLater()
    }

    internal fun applySettings(
        syncEnabled: Boolean?,
        update: JsoninjaSettingsData.() -> Unit,
        resolveConflict: (Boolean) -> SyncConflictChoice
    ): Boolean {
        val preference = JsoninjaSettingsSyncPreferenceState.getInstance()
        val conflict = synchronized(this) {
            val currentSync = preference.isSettingsSyncEnabled
            val current = settingsFor(currentSync)
            val original = current.copy()
            if (syncEnabled == null || syncEnabled == currentSync) {
                current.update()
                if (current == original) return true
                return@synchronized null
            }

            val edited = original.copy().apply(update)
            val destination = settingsFor(syncEnabled)
            edited.hasMigratedProjectSettings = edited.hasMigratedProjectSettings || destination.hasMigratedProjectSettings ||
                    edited.hasCustomSettings()
            if (destination.hasCustomSettings() && !destination.hasSameValues(edited)) {
                return@synchronized SyncConflict(syncEnabled, original, destination.copy(), edited)
            }
            destination.copySettingsFrom(edited)
            preference.isSettingsSyncEnabled = syncEnabled
            null
        }

        if (conflict != null) {
            val choice = resolveConflict(conflict.targetSync)
            if (choice == SyncConflictChoice.CANCEL) return false
            synchronized(this) {
                // Migration or a settings reload may have changed either store during the modal prompt.
                val destination = settingsFor(conflict.targetSync)
                if (preference.isSettingsSyncEnabled == conflict.targetSync ||
                    activeSettings() != conflict.original || destination != conflict.saved
                ) return false
                if (choice == SyncConflictChoice.USE_CURRENT) destination.copySettingsFrom(conflict.edited)
                preference.isSettingsSyncEnabled = conflict.targetSync
            }
        }
        notifySettingsChanged()
        return true
    }

    private class SyncConflict(
        val targetSync: Boolean,
        val original: JsoninjaSettingsData,
        val saved: JsoninjaSettingsData,
        val edited: JsoninjaSettingsData
    )

    fun notifySettingsChanged() {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            notifySettingsChangedLater()
            return
        }
        ProjectManager.getInstance().openProjects.forEach { project ->
            if (!project.isDisposed) {
                project.messageBus.syncPublisher(JsoninjaSettingsListener.TOPIC).onSettingsChanged(this)
            }
        }
    }

    private fun notifySettingsChangedLater() {
        val application = ApplicationManager.getApplication()
        application.invokeLater {
            if (!application.isDisposed) notifySettingsChanged()
        }
    }

    companion object {
        fun isSettingsSyncEnabled(): Boolean {
            return JsoninjaSettingsSyncPreferenceState.getInstance().isSettingsSyncEnabled
        }

        fun setSettingsSyncEnabled(project: Project, isEnabled: Boolean): JsoninjaSettingsState {
            val instance = getInstance(project)
            instance.applySettings(isEnabled, {}) { SyncConflictChoice.USE_CURRENT }
            return instance
        }

        fun getInstance(project: Project): JsoninjaSettingsState {
            return getApplicationInstance().also { it.migrateFromLegacyProjectSettings(project) }
        }

        private fun getApplicationInstance(): JsoninjaSettingsState {
            return ApplicationManager.getApplication().service<JsoninjaSettingsState>()
        }
    }
}

internal enum class SyncConflictChoice { USE_CURRENT, USE_SAVED, CANCEL }

data class JsoninjaSettingsData(
    var indentSize: Int = 2,
    var sortKeys: Boolean = false,
    var jsonFormatState: String = JsonFormatState.PRETTIFY.name,
    var iconPack: String = JsonIconPack.VERSION_3.name,
    var pasteFormatState: String = JsonFormatState.PRETTIFY.name,
    var diffDisplayMode: String = JsonDiffDisplayMode.WINDOW.name,
    var diffSortKeys: Boolean = true,
    var jsonQueryType: String = JsonQueryType.JAYWAY_JSONPATH.name,
    var jsonToTypeLastLanguage: String = SupportedLanguage.KOTLIN.name,
    var jsonToTypeDefaultNaming: String = "AUTO",
    var jsonToTypeNullableByDefault: Boolean = true,
    var jsonToTypeAnnotationStyle: String = "NONE",
    var jsonToTypeUsesExperimentalGoUnionTypes: Boolean = false,
    var typeToJsonLastLanguage: String = SupportedLanguage.KOTLIN.name,
    var typeToJsonFieldsMode: String = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL.name,
    var typeToJsonIncludesNullableFieldWithNullValue: Boolean = true,
    var typeToJsonUsesRealisticSampleData: Boolean = true,
    var typeToJsonOutputCount: Int = 1,
    var typeToJsonFormatState: String = JsonFormatState.PRETTIFY.name,
    var largeFileThresholdMB: Int = 2,
    var showLargeFileWarning: Boolean = true,
    var hasMigratedProjectSettings: Boolean = false
) {

    fun copySettingsFrom(settings: JsoninjaSettingsData) {
        indentSize = settings.indentSize
        sortKeys = settings.sortKeys
        jsonFormatState = settings.jsonFormatState
        iconPack = settings.iconPack
        pasteFormatState = settings.pasteFormatState
        diffDisplayMode = settings.diffDisplayMode
        diffSortKeys = settings.diffSortKeys
        jsonQueryType = settings.jsonQueryType
        jsonToTypeLastLanguage = settings.jsonToTypeLastLanguage
        jsonToTypeDefaultNaming = settings.jsonToTypeDefaultNaming
        jsonToTypeNullableByDefault = settings.jsonToTypeNullableByDefault
        jsonToTypeAnnotationStyle = settings.jsonToTypeAnnotationStyle
        jsonToTypeUsesExperimentalGoUnionTypes = settings.jsonToTypeUsesExperimentalGoUnionTypes
        typeToJsonLastLanguage = settings.typeToJsonLastLanguage
        typeToJsonFieldsMode = settings.typeToJsonFieldsMode
        typeToJsonIncludesNullableFieldWithNullValue = settings.typeToJsonIncludesNullableFieldWithNullValue
        typeToJsonUsesRealisticSampleData = settings.typeToJsonUsesRealisticSampleData
        typeToJsonOutputCount = settings.typeToJsonOutputCount
        typeToJsonFormatState = settings.typeToJsonFormatState
        largeFileThresholdMB = settings.largeFileThresholdMB
        showLargeFileWarning = settings.showLargeFileWarning
        hasMigratedProjectSettings = settings.hasMigratedProjectSettings
    }

    internal fun migrateFrom(legacy: JsoninjaLegacyProjectSettingsState): Boolean {
        if (hasMigratedProjectSettings) return false
        if (hasCustomSettings()) {
            hasMigratedProjectSettings = true
            return false
        }
        if (!legacy.hasCustomSettings()) return false
        copySettingsFrom(legacy)
        hasMigratedProjectSettings = true
        return true
    }

    fun copySettingsFrom(settings: JsoninjaLegacyProjectSettingsState) {
        indentSize = settings.indentSize
        sortKeys = settings.sortKeys
        jsonFormatState = settings.jsonFormatState
        iconPack = settings.iconPack
        pasteFormatState = settings.pasteFormatState
        diffDisplayMode = settings.diffDisplayMode
        // An absent legacy option used to mean false; keep the new default unless explicitly stored.
        settings.diffSortKeys?.let { diffSortKeys = it }
        jsonQueryType = settings.jsonQueryType
        jsonToTypeLastLanguage = settings.jsonToTypeLastLanguage
        jsonToTypeDefaultNaming = settings.jsonToTypeDefaultNaming
        jsonToTypeNullableByDefault = settings.jsonToTypeNullableByDefault
        jsonToTypeAnnotationStyle = settings.jsonToTypeAnnotationStyle
        jsonToTypeUsesExperimentalGoUnionTypes = settings.jsonToTypeUsesExperimentalGoUnionTypes
        typeToJsonLastLanguage = settings.typeToJsonLastLanguage
        typeToJsonFieldsMode = settings.typeToJsonFieldsMode
        typeToJsonIncludesNullableFieldWithNullValue = settings.typeToJsonIncludesNullableFieldWithNullValue
        typeToJsonUsesRealisticSampleData = settings.typeToJsonUsesRealisticSampleData
        typeToJsonOutputCount = settings.typeToJsonOutputCount
        typeToJsonFormatState = settings.typeToJsonFormatState
        largeFileThresholdMB = settings.largeFileThresholdMB
        showLargeFileWarning = settings.showLargeFileWarning
    }

    internal fun hasSameValues(other: JsoninjaSettingsData): Boolean =
        this == other.copy(hasMigratedProjectSettings = hasMigratedProjectSettings)

    fun hasCustomSettings(): Boolean = this != JsoninjaSettingsData(hasMigratedProjectSettings = hasMigratedProjectSettings)
}

@State(
    name = "JsoninjaApplicationSettingsState",
    storages = [Storage("jsoninja.xml")],
    category = SettingsCategory.PLUGINS
)
class JsoninjaSyncedSettingsState : PersistentStateComponent<JsoninjaSettingsData> {
    var settings = JsoninjaSettingsData()
        private set

    override fun getState(): JsoninjaSettingsData {
        return settings
    }

    private var initialized = false

    override fun initializeComponent() {
        initialized = true
    }

    override fun loadState(state: JsoninjaSettingsData) {
        val changed = initialized && !settings.hasSameValues(state)
        settings = state
        if (changed) {
            val application = ApplicationManager.getApplication()
            application.invokeLater {
                if (!application.isDisposed && JsoninjaSettingsState.isSettingsSyncEnabled()) {
                    application.getServiceIfCreated(JsoninjaSettingsState::class.java)?.notifySettingsChanged()
                }
            }
        }
    }
}

@Service(Service.Level.APP)
@State(
    name = "JsoninjaLocalSettingsState",
    storages = [Storage("jsoninja-local.xml", roamingType = RoamingType.DISABLED)]
)
class JsoninjaLocalSettingsState : PersistentStateComponent<JsoninjaSettingsData> {
    var settings = JsoninjaSettingsData()
        private set

    override fun getState(): JsoninjaSettingsData {
        return settings
    }

    override fun loadState(state: JsoninjaSettingsData) {
        settings = state
    }
}

@Service(Service.Level.APP)
@State(
    name = "JsoninjaSettingsSyncPreferenceState",
    storages = [Storage("jsoninja-sync-preferences.xml", roamingType = RoamingType.DISABLED)]
)
class JsoninjaSettingsSyncPreferenceState : PersistentStateComponent<JsoninjaSettingsSyncPreferenceState> {
    var isSettingsSyncEnabled: Boolean = true

    override fun getState(): JsoninjaSettingsSyncPreferenceState {
        return this
    }

    override fun loadState(state: JsoninjaSettingsSyncPreferenceState) {
        isSettingsSyncEnabled = state.isSettingsSyncEnabled
    }

    companion object {
        fun getInstance(): JsoninjaSettingsSyncPreferenceState {
            return ApplicationManager.getApplication().service<JsoninjaSettingsSyncPreferenceState>()
        }
    }
}

@Service(Service.Level.PROJECT)
@State(name = "JsoninjaSettingsState", storages = [Storage("jsoninja.xml")])
class JsoninjaLegacyProjectSettingsState : PersistentStateComponent<JsoninjaLegacyProjectSettingsState> {
    var indentSize: Int = 2
    var sortKeys: Boolean = false
    var jsonFormatState: String = JsonFormatState.PRETTIFY.name
    var iconPack: String = JsonIconPack.VERSION_3.name
    var pasteFormatState: String = JsonFormatState.PRETTIFY.name
    var diffDisplayMode: String = JsonDiffDisplayMode.WINDOW.name
    var diffSortKeys: Boolean? = null
    var jsonQueryType: String = JsonQueryType.JAYWAY_JSONPATH.name
    var jsonToTypeLastLanguage: String = SupportedLanguage.KOTLIN.name
    var jsonToTypeDefaultNaming: String = "AUTO"
    var jsonToTypeNullableByDefault: Boolean = true
    var jsonToTypeAnnotationStyle: String = "NONE"
    var jsonToTypeUsesExperimentalGoUnionTypes: Boolean = false
    var typeToJsonLastLanguage: String = SupportedLanguage.KOTLIN.name
    var typeToJsonFieldsMode: String = SchemaPropertyGenerationMode.REQUIRED_AND_OPTIONAL.name
    var typeToJsonIncludesNullableFieldWithNullValue: Boolean = true
    var typeToJsonUsesRealisticSampleData: Boolean = true
    var typeToJsonOutputCount: Int = 1
    var typeToJsonFormatState: String = JsonFormatState.PRETTIFY.name
    var largeFileThresholdMB: Int = 2
    var showLargeFileWarning: Boolean = true

    override fun getState(): JsoninjaLegacyProjectSettingsState {
        return this
    }

    override fun loadState(state: JsoninjaLegacyProjectSettingsState) {
        indentSize = state.indentSize
        sortKeys = state.sortKeys
        jsonFormatState = state.jsonFormatState
        iconPack = state.iconPack
        pasteFormatState = state.pasteFormatState
        diffDisplayMode = state.diffDisplayMode
        diffSortKeys = state.diffSortKeys
        jsonQueryType = state.jsonQueryType
        jsonToTypeLastLanguage = state.jsonToTypeLastLanguage
        jsonToTypeDefaultNaming = state.jsonToTypeDefaultNaming
        jsonToTypeNullableByDefault = state.jsonToTypeNullableByDefault
        jsonToTypeAnnotationStyle = state.jsonToTypeAnnotationStyle
        jsonToTypeUsesExperimentalGoUnionTypes = state.jsonToTypeUsesExperimentalGoUnionTypes
        typeToJsonLastLanguage = state.typeToJsonLastLanguage
        typeToJsonFieldsMode = state.typeToJsonFieldsMode
        typeToJsonIncludesNullableFieldWithNullValue = state.typeToJsonIncludesNullableFieldWithNullValue
        typeToJsonUsesRealisticSampleData = state.typeToJsonUsesRealisticSampleData
        typeToJsonOutputCount = state.typeToJsonOutputCount
        typeToJsonFormatState = state.typeToJsonFormatState
        largeFileThresholdMB = state.largeFileThresholdMB
        showLargeFileWarning = state.showLargeFileWarning
    }

    fun hasCustomSettings(): Boolean {
        val defaultSettings = JsoninjaLegacyProjectSettingsState()
        return indentSize != defaultSettings.indentSize ||
                sortKeys != defaultSettings.sortKeys ||
                jsonFormatState != defaultSettings.jsonFormatState ||
                iconPack != defaultSettings.iconPack ||
                pasteFormatState != defaultSettings.pasteFormatState ||
                diffDisplayMode != defaultSettings.diffDisplayMode ||
                diffSortKeys != defaultSettings.diffSortKeys ||
                jsonQueryType != defaultSettings.jsonQueryType ||
                jsonToTypeLastLanguage != defaultSettings.jsonToTypeLastLanguage ||
                jsonToTypeDefaultNaming != defaultSettings.jsonToTypeDefaultNaming ||
                jsonToTypeNullableByDefault != defaultSettings.jsonToTypeNullableByDefault ||
                jsonToTypeAnnotationStyle != defaultSettings.jsonToTypeAnnotationStyle ||
                jsonToTypeUsesExperimentalGoUnionTypes != defaultSettings.jsonToTypeUsesExperimentalGoUnionTypes ||
                typeToJsonLastLanguage != defaultSettings.typeToJsonLastLanguage ||
                typeToJsonFieldsMode != defaultSettings.typeToJsonFieldsMode ||
                typeToJsonIncludesNullableFieldWithNullValue != defaultSettings.typeToJsonIncludesNullableFieldWithNullValue ||
                typeToJsonUsesRealisticSampleData != defaultSettings.typeToJsonUsesRealisticSampleData ||
                typeToJsonOutputCount != defaultSettings.typeToJsonOutputCount ||
                typeToJsonFormatState != defaultSettings.typeToJsonFormatState ||
                largeFileThresholdMB != defaultSettings.largeFileThresholdMB ||
                showLargeFileWarning != defaultSettings.showLargeFileWarning
    }
}
