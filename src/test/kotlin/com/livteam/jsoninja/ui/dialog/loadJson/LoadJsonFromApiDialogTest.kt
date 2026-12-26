package com.livteam.jsoninja.ui.dialog.loadJson

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiHeaderEntry
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import javax.swing.JTable
import javax.swing.JTextField

class LoadJsonFromApiDialogTest : BasePlatformTestCase() {
    fun testOnlyWholePastesAreImportedAndInvalidPastesLeaveTheDraftIntact() {
        val view = LoadJsonFromApiDialogView(project)
        try {
            view.component
            val url = view.getRequestUrlComponent() as JTextField
            var imports = 0
            view.setOnCurlPasted { command ->
                imports++
                CurlCommandParser.parse(command)?.let(view::applyRequest)
            }
            url.replaceSelection("curl https://example.invalid -XPATCH -u 'alice: pass ' -d 'x=1'")
            assertEquals(1, imports)
            assertEquals(" pass ", view.getBasicPasswordText())
            url.selectAll()
            url.replaceSelection("curl https://a.invalid --next https://b.invalid")
            assertEquals(2, imports)
            assertEquals("https://example.invalid", view.getRequestUrlText())
            assertEquals(ApiRequestMethod.PATCH, view.getSelectedRequestMethod())
            assertEquals("x=1", view.getRequestBodyText())
            assertEquals(" pass ", view.getBasicPasswordText())
            url.text = ""
            "curl https://example.invalid".forEach { url.replaceSelection(it.toString()) }
            assertEquals(2, imports)
            assertEquals("x=1", view.getRequestBodyText())
        } finally {
            view.dispose()
        }
    }

    fun testReadingHeadersForSummaryDoesNotReenterCellCommit() {
        val view = LoadJsonFromApiDialogView(project)
        try {
            view.component
            view.applyRequest(requireNotNull(CurlCommandParser.parse("curl https://example.invalid -H 'X-Key: old'")))
            val table = view.getHeadersComponent() as JTable
            assertTrue(table.editCellAt(0, 1))
            (table.editorComponent as JTextField).text = "new"
            assertEquals(listOf(ApiHeaderEntry("X-Key", "old")), view.getHeaders())
            assertTrue(table.isEditing)
            var events = 0
            view.setOnInputsChanged {
                events++
                assertEquals(1, events)
                assertEquals(listOf(ApiHeaderEntry("X-Key", "new")), view.getHeaders())
            }
            assertTrue(view.commitHeaderEdit())
            assertEquals(1, events)
            assertFalse(table.isEditing)
        } finally {
            view.dispose()
        }
    }

    fun testResponseStatusAndJsonPresenceAreIndependentAndDiagnosticsDoNotEchoPayloads() {
        val mapper = JsonObjectMapperService()
        fun result(status: Int, body: String) = classifyApiResponse(ApiHttpResponse(status, body), mapper)
        val empty = result(204, "")
        assertTrue(empty.error.orEmpty().contains("204"))
        assertNull(empty.json)
        val invalid = result(201, "/* private-response */")
        assertTrue(invalid.error.orEmpty().contains("201"))
        assertFalse(invalid.error.orEmpty().contains("private-response"))
        assertNull(invalid.json)
        assertNull(result(200, "{} []").json)
        assertNull(result(400, "// nothing").json)
        val error = result(401, """{"detail":"private-response"}""")
        assertTrue(error.error.orEmpty().contains("401"))
        assertFalse(error.error.orEmpty().contains("private-response"))
        assertNotNull(error.json)
        assertEquals(ApiLoadResult(200, "null", null), result(200, "null"))
    }
}
