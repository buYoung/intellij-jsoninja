package com.livteam.jsoninja.ui.dialog.loadJson

import com.intellij.credentialStore.Credentials
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.livteam.jsoninja.services.JsonObjectMapperService
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiHeaderEntry
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiLoadRequest
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import kotlinx.coroutines.CancellationException

class ApiRequestHistoryStorageTest : BasePlatformTestCase() {
    private val mapper = JsonObjectMapperService().standardObjectMapper
    private val vault = mutableMapOf<String, Credentials>()
    private val endpoint = "https://example.invalid/a%2Fb"
    private val request = ApiLoadRequest(
        ApiRequestMethod.POST, endpoint, ApiAuthorizationType.BASIC,
        "alice", "password-one", "", "private-body",
    )

    private inner class History(projectLocation: String) {
        var raw: String? = null
        var failMetadataWrite = false
        var failCredentialWrite = false
        var beforeCredentialRead: (() -> Unit)? = null
        var credentialReads = 0
        val storage = ApiRequestHistoryStorage(
            projectLocation, mapper, { raw },
            { value ->
                check(!failMetadataWrite)
                raw = value
            },
            { attributes ->
                credentialReads++
                beforeCredentialRead?.invoke()
                vault[attributes.serviceName]
            },
            { attributes, credentials ->
                if (credentials == null) vault.remove(attributes.serviceName)
                else {
                    check(!failCredentialWrite)
                    vault[attributes.serviceName] = credentials
                }
            },
        )
    }

    fun testRequestAndLegacyHistoryKeepOnlySafeMetadata() {
        val history = History("project-a")
        val url = "https://user:private-info@example.invalid/a%2Fb?key=private-query#private-fragment"
        val headers = listOf(
            ApiHeaderEntry("Accept", "application/json"),
            ApiHeaderEntry("AUTHORIZATION", "private-auth"),
            ApiHeaderEntry("Cookie", "private-cookie"),
            ApiHeaderEntry("X-Partner-Code", "private-key"),
        )
        history.raw = """[{"url":"$url","method":"POST","authorizationType":"BASIC",
            "basicUsername":"alice","requestBodyText":"private-body","headers":${mapper.writeValueAsString(headers)}}]"""
        val legacy = history.storage.loadHistory().single()
        assertEquals(endpoint, legacy.url)
        assertEquals(ApiStoredSecrets(), history.storage.loadSecrets(legacy))
        assertEquals(0, history.credentialReads)
        assertFalse(history.raw!!.contains("private-"))
        assertFalse(history.raw!!.contains("alice"))

        val saved = history.storage.saveRequest(request.copy(requestUrl = url, headers = headers)).first()
        val restored = history.storage.toApiLoadRequest(saved)
        assertEquals(endpoint, restored.requestUrl)
        assertEquals("", restored.requestBodyText)
        assertEquals("", restored.basicUsername)
        assertEquals(headers.map { it.name }, restored.headers.map { it.name })
        assertEquals(listOf("application/json", "", "", ""), restored.headers.map { it.value })
        assertFalse(history.raw!!.contains("private-"))
        assertFalse(history.raw!!.contains("alice"))
        assertFalse(history.raw!!.contains("password-one"))
        assertFalse(history.raw!!.contains("displayLabel"))
        assertEquals(ApiStoredSecrets("alice", "password-one"), history.storage.loadSecrets(saved))
        assertEquals(ApiStoredSecrets(), history.storage.loadSecrets(legacy))
    }

    fun testRestoredDeleteRequiresMissingInputsAndPreservesCurlRedirectPolicyAndSpaces() {
        val storage = History("project-a").storage
        val curl = requireNotNull(CurlCommandParser.parse("curl -X DELETE '$endpoint?id=42' -u 'alice:   ' -d 'id=42'"))
        storage.saveRequest(curl)
        val item = storage.loadHistory().single()
        val restored = storage.toApiLoadRequest(item)
        assertFalse(restored.followRedirects)
        assertEquals("   ", storage.loadSecrets(item).basicPassword)
        assertTrue(item.requiresConfirmation(restored))
        assertTrue(item.requiresConfirmation(restored.copy(requestUrl = curl.requestUrl)))
        assertTrue(item.requiresConfirmation(restored.copy(requestUrl = "$endpoint#?id=42", requestBodyText = "id=42")))
        assertFalse(item.requiresConfirmation(curl))
        storage.saveRequest(curl.copy(requestUrl = endpoint, requestBodyText = "", followRedirects = true))
        val complete = storage.loadHistory().single()
        assertFalse(complete.requiresConfirmation(storage.toApiLoadRequest(complete)))
        assertTrue(complete.followRedirects)
    }

    fun testLargeLegacyBodyIsSkippedAndMigratedOnlyAfterValidatingTheEntireHistory() {
        val history = History("project-a")
        val raw = """[{"requestBodyText":"${"private-body".repeat(30_000)}","method":"POST",
            "url":"$endpoint?private-query","basicUsername":"alice"},{"url":"$endpoint/plain","requestBodyText":""}]"""
        history.raw = "$raw false"
        assertNull(history.storage.loadHistoryOrNull())
        assertEquals("$raw false", history.raw)
        history.raw = raw
        val items = history.storage.loadHistory()
        assertEquals(listOf(endpoint, "$endpoint/plain"), items.map { it.url })
        assertTrue(items.first().hasOmittedBody && items.first().hasOmittedQuery)
        assertFalse(items.last().requiresConfirmation(history.storage.toApiLoadRequest(items.last())))
        assertTrue(history.raw!!.length < 1024)
        assertFalse(history.raw!!.contains("private-"))
        assertFalse(history.raw!!.contains("alice"))
        assertEquals(items, history.storage.loadHistory())
        assertEquals(3, history.storage.saveRequest(request).size)
    }

    fun testUnreadableHistoryRequiresExplicitResetAndRechecksForConcurrentRepair() {
        val history = History("project-a")
        history.raw = "[{"
        assertNull(history.storage.loadHistoryOrNull())
        assertEquals("[{", history.raw)
        history.storage.clearHistory(null)
        val saved = history.storage.saveRequest(request).single()
        history.storage.clearHistory(null)
        assertEquals(saved, history.storage.loadHistory().single())
    }

    fun testClearOnlyDeletesConfirmedHistoryAndItsOwnCredentials() {
        val first = History("project-a")
        val second = History("project-b")
        val initial = first.storage.saveRequest(request)
        val other = second.storage.saveRequest(request).single()
        val latest = first.storage.saveRequest(request.copy(basicUsername = "bob"))
        first.storage.clearHistory(initial)
        assertEquals(latest, first.storage.loadHistory())
        assertEquals(3, vault.size)
        first.storage.clearHistory(latest)
        assertEmpty(first.storage.loadHistory())
        assertEquals(1, vault.size)
        assertEquals(request.basicPassword, second.storage.loadSecrets(other).basicPassword)
    }

    fun testProjectMethodAccountAndAuthTypeCannotBorrowOrClearCredentials() {
        val a = History("project-a")
        val b = History("project-b")
        val post = a.storage.saveRequest(request).first()
        b.raw = a.raw
        assertEquals(ApiStoredSecrets(), b.storage.loadSecrets(post))
        val otherProject = b.storage.saveRequest(request.copy(basicPassword = "other-project")).first()
        val get = a.storage.saveRequest(request.copy(requestMethod = ApiRequestMethod.GET, basicPassword = "get-pass")).first()
        val bob = a.storage.saveRequest(request.copy(basicUsername = "bob", basicPassword = "bob-pass")).first()
        val bearer = a.storage.saveRequest(request.copy(authorizationType = ApiAuthorizationType.BEARER, bearerToken = "token-one")).first()
        val otherBearer = a.storage.saveRequest(request.copy(authorizationType = ApiAuthorizationType.BEARER, bearerToken = "token-two")).first()
        val items = a.storage.saveRequest(request.copy(authorizationType = ApiAuthorizationType.NONE))
        assertEquals(6, items.size)
        assertEquals(6, items.map { it.displayLabel }.distinct().size)
        assertFalse(a.raw!!.contains("token-"))
        assertEquals(ApiStoredSecrets("alice", "password-one"), a.storage.loadSecrets(post))
        assertEquals(ApiStoredSecrets("alice", "get-pass"), a.storage.loadSecrets(get))
        assertEquals(ApiStoredSecrets("bob", "bob-pass"), a.storage.loadSecrets(bob))
        assertEquals(ApiStoredSecrets(bearerToken = "token-one"), a.storage.loadSecrets(bearer))
        assertEquals(ApiStoredSecrets(bearerToken = "token-two"), a.storage.loadSecrets(otherBearer))
        assertEquals(ApiStoredSecrets("alice", "other-project"), b.storage.loadSecrets(otherProject))
    }

    fun testFailedWritesPreservePreviouslyCommittedVersionAndSuccessfulRotationRetiresIt() {
        val history = History("project-a")
        val first = history.storage.saveRequest(request).single()
        val initial = history.raw
        val replacement = request.copy(basicPassword = "new-pass")
        history.failCredentialWrite = true
        assertEquals(listOf(first), history.storage.saveRequest(replacement))
        history.failCredentialWrite = false
        history.failMetadataWrite = true
        assertEquals(listOf(first), history.storage.saveRequest(replacement))
        assertEquals(initial, history.raw)
        assertEquals(1, vault.size)
        assertEquals(ApiStoredSecrets("alice", "password-one"), history.storage.loadSecrets(first))
        history.failMetadataWrite = false
        val current = history.storage.saveRequest(replacement).single()
        assertEquals(1, vault.size)
        assertEquals(first.displayLabel, current.displayLabel)
        assertEquals(ApiStoredSecrets(), history.storage.loadSecrets(first))
        assertEquals(ApiStoredSecrets("alice", "new-pass"), history.storage.loadSecrets(current))
    }

    fun testCancellationDuringCredentialVerificationRollsBackOnlyTheStagedVersion() {
        val history = History("project-a")
        val first = history.storage.saveRequest(request).single()
        val initial = history.raw
        val committed = vault.keys.toSet()
        var cancelled = false
        history.beforeCredentialRead = { cancelled = vault.size > 1 }
        try {
            history.storage.saveRequest(request.copy(basicPassword = "replacement")) {
                if (cancelled) throw CancellationException()
            }
            fail("Expected cancellation before metadata publication")
        } catch (_: CancellationException) {
            assertTrue(cancelled)
        }
        history.beforeCredentialRead = null
        assertEquals(initial, history.raw)
        assertEquals(committed, vault.keys)
        assertEquals(ApiStoredSecrets("alice", "password-one"), history.storage.loadSecrets(first))
    }

    fun testConcurrentChangeWhilePasswordSafeIsOpenCannotPublishOrRestoreStaleCredentials() {
        val history = History("project-a")
        val first = history.storage.saveRequest(request).single()
        val changed = """[{"url":"$endpoint/changed"}]"""
        history.beforeCredentialRead = { history.raw = changed }
        assertEquals(ApiStoredSecrets(), history.storage.loadSecrets(first))
        assertEquals(1, vault.size)
        history.raw = null
        val actual = history.storage.saveRequest(request)
        assertEquals("$endpoint/changed", actual.single().url)
        assertEquals(actual, history.storage.loadHistory())
        assertEquals(1, vault.size)
    }

    fun testEvictionRetiresOnlyTheExpiredCredential() {
        val history = History("project-a")
        val expired = history.storage.saveRequest(request).single()
        val other = History("project-b")
        val retained = other.storage.saveRequest(request).single()
        repeat(15) { history.storage.saveRequest(request.copy(requestUrl = "$endpoint/$it")) }
        assertEquals(15, history.storage.loadHistory().size)
        assertEquals(16, vault.size)
        assertEquals(ApiStoredSecrets(), history.storage.loadSecrets(expired))
        assertEquals(ApiStoredSecrets("alice", "password-one"), other.storage.loadSecrets(retained))
    }

    fun testCorruptItemDoesNotHideGoodNeighborsAndUnreadableHistoryIsNeverReplaced() {
        val history = History("project-a")
        history.raw = """[{"url":"$endpoint/1"},{"url":"$endpoint/2","headers":[{}]},
            {"url":"$endpoint/2","headers":[null]},{"url":"$endpoint/3"}]"""
        assertEquals(listOf("$endpoint/1", "$endpoint/3"), history.storage.loadHistory().map { it.url })
        assertEquals(3, history.storage.saveRequest(request).size)
        val committed = vault.keys.toSet()
        for (unreadable in listOf("[{", "{}", "[] false", "[{}]", "[" + " ".repeat(300_000) + "]")) {
            history.raw = unreadable
            assertTrue(history.storage.loadHistory().isEmpty())
            assertTrue(history.storage.saveRequest(request).isEmpty())
            assertEquals(unreadable, history.raw)
            assertEquals(committed, vault.keys)
        }
    }
}
