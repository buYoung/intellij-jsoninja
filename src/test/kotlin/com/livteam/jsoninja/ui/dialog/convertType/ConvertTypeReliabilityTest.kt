package com.livteam.jsoninja.ui.dialog.convertType

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.ui.ComboBox
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorTextField
import com.intellij.ui.components.JBTabbedPane
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.model.SupportedLanguage
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.services.typeConversion.JsonToTypeAnnotationStyle
import com.livteam.jsoninja.services.typeConversion.JsonToTypeConversionOptions
import com.livteam.jsoninja.services.typeConversion.JsonToTypeConversionService
import com.livteam.jsoninja.services.typeConversion.NamingConvention
import com.livteam.jsoninja.settings.JsoninjaSettingsState
import com.livteam.jsoninja.ui.component.convertType.CodeInputPanel
import com.livteam.jsoninja.ui.component.convertType.CodePreviewPanel
import com.livteam.jsoninja.utils.ConvertResultUtils
import java.awt.Component
import java.awt.Container
import java.util.concurrent.TimeUnit

class ConvertTypeReliabilityTest : BasePlatformTestCase() {
    fun testInsertAtCaretAndReplaceOnlySelectedText() {
        myFixture.configureByText("sample.txt", "left<caret>right")
        val editor = myFixture.editor
        assertTrue(ConvertResultUtils.insertToEditor("X", project, ConvertResultUtils.EditorTarget(editor)))
        assertEquals("leftXright", editor.document.text)
        assertEquals(5, editor.caretModel.offset)
        editor.selectionModel.setSelection(4, 5)
        assertTrue(ConvertResultUtils.insertToEditor("new", project, ConvertResultUtils.EditorTarget(editor)))
        assertEquals("leftnewright", editor.document.text)
        assertFalse(editor.selectionModel.hasSelection())
    }

    fun testEditorInsertionRejectsChangedCaretSelectionStampAndReadOnlyDocument() {
        myFixture.configureByText("sample.txt", "a<caret>bc")
        val editor = myFixture.editor
        val original = ConvertResultUtils.EditorTarget(editor)
        editor.caretModel.moveToOffset(2)
        assertFalse(ConvertResultUtils.insertToEditor("!", project, original))
        editor.selectionModel.setSelection(0, 2)
        val selected = ConvertResultUtils.EditorTarget(editor)
        editor.selectionModel.setSelection(1, 2)
        assertFalse(ConvertResultUtils.insertToEditor("!", project, selected))
        val previous = ConvertResultUtils.EditorTarget(editor)
        WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(3, "d") }
        assertFalse(ConvertResultUtils.insertToEditor("!", project, previous))
        val current = ConvertResultUtils.EditorTarget(editor)
        editor.document.setReadOnly(true)
        try {
            assertFalse(ConvertResultUtils.insertToEditor("!", project, current))
        } finally {
            editor.document.setReadOnly(false)
        }
        assertEquals("abcd", editor.document.text)
    }

    fun testJson5DestinationCompatibilityIsDirectional() {
        assertTrue(isCompatibleFileExtension("JSON5", "json"))
        assertTrue(isCompatibleFileExtension("json5", "json5"))
        assertFalse(isCompatibleFileExtension("json", "JSON5"))
        assertTrue(isCompatibleFileExtension("tsx", "ts"))
        assertFalse(isCompatibleFileExtension("kt", "ts"))
    }

    fun testSeedRequiresAValueAndAcceptsTrailingCommentsBeyondTheFormerScanLimit() {
        val mapper = JsonObjectMapperService()
        val resolver = ConvertTypeInputSeedResolver(mapper)
        val jsdoc = "/** @typedef {{id: number}} Record */"
        assertEquals(ConvertTypeSeedResolution(1, "", jsdoc, SupportedLanguage.JSDOC), resolver.resolve(jsdoc, "mjs"))
        assertEquals(0, resolver.resolve("null", "js").selectedTabIndex)
        val json5 = "{value:'${"a".repeat(17_000)}',} // trailing comment"
        assertEquals(json5, resolver.resolve(json5, "ts").jsonInputText)
        assertEquals(json5, resolver.resolve(json5, "ts", forcedTabIndex = 1).typeInputText)
        assertEquals(jsdoc, resolver.resolve(jsdoc, "js", forcedTabIndex = 0).jsonInputText)
        assertNotNull(JsonToTypeDialogValidator(mapper.objectMapper).getJsonErrorMessage(jsdoc))
        assertNull(JsonToTypeDialogValidator(mapper.objectMapper).getJsonErrorMessage("null"))
        val options = JsonToTypeConversionOptions(namingConvention = NamingConvention.CAMEL_CASE, annotationStyle = JsonToTypeAnnotationStyle.NONE)
        val result = runCatching {
            project.getService(JsonToTypeConversionService::class.java).convert(jsdoc, SupportedLanguage.KOTLIN, options)
        }
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    fun testDetectedLanguageAndSameLanguageSyncDoNotOverwriteSavedOptions() {
        val settings = JsoninjaSettingsState.getInstance(project)
        val jsonSettings = JsonToTypeDialogSettingsAdapter(settings)
        val typeSettings = TypeToJsonDialogSettingsAdapter(settings)
        val previousNaming = settings.jsonToTypeDefaultNaming
        val previousExperimental = settings.jsonToTypeUsesExperimentalGoUnionTypes
        val previousJson = jsonSettings.load()
        val previousType = typeSettings.load()
        val custom = previousJson.copy(
            language = SupportedLanguage.KOTLIN,
            namingConvention = NamingConvention.SNAKE_CASE,
            annotationStyle = JsonToTypeAnnotationStyle.KOTLIN_SERIAL_NAME,
        )
        try {
            jsonSettings.save(custom)
            typeSettings.save(previousType.copy(language = SupportedLanguage.KOTLIN))
            val presenter = ConvertTypeDialogPresenter(project, ConvertTypeSeedResolution(1, "", "class A {}", SupportedLanguage.JAVA))
            try {
                val selectors = descendants(presenter.component).filterIsInstance<ComboBox<*>>().filter { it.selectedItem is SupportedLanguage }
                assertEquals(listOf(SupportedLanguage.JAVA, SupportedLanguage.JAVA), selectors.map { it.selectedItem })
                val input = descendants(presenter.component).filterIsInstance<CodeInputPanel>().single()
                input.setText("class B {}")
                val tabs = descendants(presenter.component).filterIsInstance<JBTabbedPane>().single()
                tabs.selectedIndex = 0
                tabs.selectedIndex = 1
                assertEquals("class B {}", input.getText())
                assertEquals(SupportedLanguage.KOTLIN, typeSettings.load().language)
                assertEquals(custom, jsonSettings.load())
                selectors.last().selectedItem = SupportedLanguage.KOTLIN
                selectors.first().selectedItem = SupportedLanguage.KOTLIN
                assertEquals(custom, jsonSettings.load())
                assertTrue(SupportedLanguage.TYPESCRIPT.usesOriginalJsonFieldNames)
                assertEquals(1, SupportedLanguage.TYPESCRIPT.availableNamingConventions.size)
            } finally {
                presenter.dispose()
            }
        } finally {
            jsonSettings.save(previousJson)
            settings.jsonToTypeDefaultNaming = previousNaming
            settings.jsonToTypeUsesExperimentalGoUnionTypes = previousExperimental
            typeSettings.save(previousType)
        }
    }

    fun testFailureKeepsReadyPreviewAndEditingImmediatelyHidesOldResult() {
        val presenter = ConvertTypeDialogPresenter(project, ConvertTypeSeedResolution(0, "{id:1}", ""))
        try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!presenter.hasCurrentPreview() && System.nanoTime() < deadline) {
                UIUtil.dispatchAllInvocationEvents()
                Thread.sleep(10)
            }
            val ready = presenter.getCurrentPreviewText()
            assertTrue(ready.isNotBlank())
            assertFalse(presenter.consumeCurrentPreview { _, _ -> false })
            assertEquals(ready, presenter.getCurrentPreviewText())
            val input = presenter.getPreferredFocusedComponent() as EditorTextField
            val preview = descendants(presenter.component).filterIsInstance<CodePreviewPanel>().first()
            val viewer = descendants(preview).filterIsInstance<EditorTextField>().single()
            assertTrue(viewer.parent.isVisible)
            WriteCommandAction.runWriteCommandAction(project) { input.document.setText("{id:2}") }
            assertFalse(viewer.parent.isVisible)
            assertFalse(presenter.hasCurrentPreview())
            assertFalse(presenter.consumeCurrentPreview { _, _ -> true })
        } finally {
            presenter.dispose()
        }
    }

    private fun descendants(component: Component): List<Component> = listOf(component) +
        if (component is Container) component.components.flatMap(::descendants) else emptyList()
}
