package com.livteam.jsoninja.ui.dialog.generateJson.schema

import com.fasterxml.jackson.core.JsonProcessingException
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.components.service
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.EditorTextField
import com.intellij.ui.SearchTextField
import com.intellij.util.ui.UIUtil
import com.livteam.jsoninja.LocalizationBundle
import com.livteam.jsoninja.services.schema.JsonSchemaDataGenerationService
import com.livteam.jsoninja.services.schema.JsonSchemaGenerationException
import com.livteam.jsoninja.ui.dialog.generateJson.GenerateJsonSessionService
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationConfig
import com.livteam.jsoninja.ui.dialog.generateJson.model.JsonGenerationMode
import com.livteam.jsoninja.ui.dialog.generateJson.schema.GenerateSchemaJsonTabPresenter.SchemaSource
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation

class GenerateSchemaJsonTabPresenterReliabilityTest : BasePlatformTestCase() {
    private val item = SchemaStoreCatalogItem("Catalog schema", "https://example.test/schema.json")
    private val draft = SchemaDraft(
        JsonGenerationConfig(generationMode = JsonGenerationMode.SCHEMA, schemaText = "{}", schemaRetrievalUri = "file:///original.json"),
        SchemaUrlInput(item.name, item, isSelectionPending = true),
    )

    fun testNewFileCancelsUrlAndReplacesSelectionAndRetrievalUriTogether() {
        val presenter = GenerateSchemaJsonTabPresenter(project, draft)
        try {
            val cancelled = startPendingLoad(presenter, fromUrl = true)
            assertNotNull(presenter.validate())
            val file = SchemaSource("  {\"type\":\"number\"}\n", "file:///new.json")
            presenter.loadSchemaSource(fromUrl = false) { file }
            awaitCondition { cancelled.isCompleted && presenter.getConfig().schemaText == file.text }
            assertEquals(file.retrievalUri, presenter.getConfig().schemaRetrievalUri)
            assertEquals(SchemaUrlInput(), presenter.getDraft().urlInput)
            assertNull(presenter.validate())
        } finally {
            presenter.dispose()
        }
    }

    fun testCurrentTabSupersedesPendingFileAndPreservesWhitespace() {
        val presenter = GenerateSchemaJsonTabPresenter(project, draft)
        try {
            val cancelled = startPendingLoad(presenter, fromUrl = false)
            val tab = "\n  true  \n"
            presenter.loadSchemaFromCurrentTab(tab)
            awaitCondition { cancelled.isCompleted }
            assertEquals(tab, presenter.getConfig().schemaText)
            assertNull(presenter.getConfig().schemaRetrievalUri)
            assertEquals(SchemaUrlInput(), presenter.getDraft().urlInput)
            assertNull(presenter.validate())
        } finally {
            presenter.dispose()
        }
    }

    fun testPartialEditCancelsFileButKeepsExistingBaseAndFullReplacementClearsIt() {
        val presenter = GenerateSchemaJsonTabPresenter(project, draft)
        try {
            val editor = presenter.getPreferredFocusedComponent() as EditorTextField
            val cancelled = startPendingLoad(presenter, fromUrl = false)
            WriteCommandAction.runWriteCommandAction(project) { editor.document.insertString(1, " ") }
            awaitCondition { cancelled.isCompleted }
            assertEquals("{ }", presenter.getConfig().schemaText)
            assertEquals(draft.config.schemaRetrievalUri, presenter.getConfig().schemaRetrievalUri)
            assertNull(presenter.validate())
            WriteCommandAction.runWriteCommandAction(project) { editor.document.setText("") }
            assertNull(presenter.getConfig().schemaRetrievalUri)
            val reopened = GenerateSchemaJsonTabPresenter(project, presenter.getDraft())
            try {
                assertEquals("", reopened.getConfig().schemaText)
                assertNotNull(reopened.validate())
            } finally {
                reopened.dispose()
            }
        } finally {
            presenter.dispose()
        }
    }

    fun testRetryRestoresCatalogUrlAndUsesFinalUrlAsBase() {
        val presenter = GenerateSchemaJsonTabPresenter(project, draft)
        try {
            presenter.loadSchemaSource(fromUrl = true) { throw IOException("download failed") }
            val pendingMessage = LocalizationBundle.message("validation.error.schema.store.load.required")
            awaitCondition { presenter.validate()?.message == pendingMessage }
            assertEquals(draft, presenter.getDraft())
            assertEquals(item.url, presenter.getDraft().urlInput.url)
            val redirected = SchemaSource("true", "https://example.test/other/final.json")
            presenter.loadSchemaSource(fromUrl = true) { redirected }
            awaitCondition { presenter.getConfig().schemaText == redirected.text }
            assertEquals(redirected.retrievalUri, presenter.getConfig().schemaRetrievalUri)
            assertEquals(item.url, presenter.getDraft().urlInput.url)
            assertFalse(presenter.getDraft().urlInput.isSelectionPending)
            assertNull(presenter.validate())
        } finally {
            presenter.dispose()
        }
    }

    fun testSuggestionRefreshKeepsSelectionButErasingSearchClearsIt() {
        val view = GenerateSchemaJsonTabView(project, draft.config, draft.urlInput)
        try {
            view.updateSchemaUrlSuggestions(emptyList(), item.name, showPopupWhenAvailable = false)
            assertEquals(item.url, view.schemaUrlInput.url)
            (view.getSchemaUrlInputComponent() as SearchTextField).textEditor.text = ""
            assertEquals(SchemaUrlInput(), view.schemaUrlInput)
        } finally {
            view.dispose()
        }
    }

    fun testValidationUsesUntrimmedInputForCaretPosition() {
        val text = "\n\n    {\"type\": ? }"
        val presenter = GenerateSchemaJsonTabPresenter(project, SchemaDraft(draft.config.copy(schemaText = text), SchemaUrlInput()))
        try {
            val field = presenter.getPreferredFocusedComponent() as EditorTextField
            field.setDisposedWith(testRootDisposable)
            val editor = checkNotNull(field.getEditor(true))
            val failure = runCatching { project.service<JsonSchemaDataGenerationService>().validateSchemaText(text) }
                .exceptionOrNull() as JsonSchemaGenerationException
            val location = checkNotNull((failure.cause as JsonProcessingException).location)
            assertNotNull(presenter.validate())
            assertEquals(location.charOffset.toInt(), editor.caretModel.offset)
        } finally {
            presenter.dispose()
        }
    }

    fun testNewDialogInvalidatesFailureRecoveryAndDisposalCancelsPendingWork() {
        val session = GenerateJsonSessionService()
        val original = session.beginDialog()
        session.rememberSession(JsonGenerationMode.SCHEMA, draft)
        assertTrue(session.isCurrentDialog(original))
        session.beginDialog()
        assertFalse(session.isCurrentDialog(original))
        val presenter = GenerateSchemaJsonTabPresenter(project, session.lastSchemaDraft)
        val cancelled = try {
            startPendingLoad(presenter, fromUrl = true)
        } finally {
            presenter.dispose()
        }
        awaitCondition { cancelled.isCompleted }
        assertEquals(draft, session.lastSchemaDraft)
    }

    private fun startPendingLoad(presenter: GenerateSchemaJsonTabPresenter, fromUrl: Boolean): CompletableDeferred<Unit> {
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        presenter.loadSchemaSource(fromUrl) {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled.complete(Unit)
            }
        }
        awaitCondition { started.isCompleted }
        return cancelled
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            UIUtil.dispatchAllInvocationEvents()
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("Schema load did not settle before the deadline", condition())
    }
}
