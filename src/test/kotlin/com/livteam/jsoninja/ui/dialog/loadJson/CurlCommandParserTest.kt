package com.livteam.jsoninja.ui.dialog.loadJson

import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiAuthorizationType
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiHeaderEntry
import com.livteam.jsoninja.ui.dialog.loadJson.model.ApiRequestMethod
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CurlCommandParserTest {
    private val url = "HTTPS://example.invalid/api"

    @Test
    fun jsonAndFormDataKeepMethodBodyAndHeaderDefaults() {
        val json = requireNotNull(CurlCommandParser.parse("""curl --json '{"a":1}' $url"""))
        assertEquals(ApiRequestMethod.POST, json.requestMethod)
        assertEquals("""{"a":1}""", json.requestBodyText)
        assertTrue(json.headers.contains(ApiHeaderEntry("Content-Type", "application/json")))
        assertTrue(json.headers.contains(ApiHeaderEntry("Accept", "application/json")))
        assertFalse(json.followRedirects)

        val form = requireNotNull(CurlCommandParser.parse("curl -L -XPATCH --url=$url -da=1 \\\n --data-urlencode 'b=x+y &~*'"))
        assertEquals(ApiRequestMethod.PATCH, form.requestMethod)
        assertEquals("a=1&b=x%2By+%26~%2A", form.requestBodyText)
        assertTrue(form.headers.contains(ApiHeaderEntry("Content-Type", "application/x-www-form-urlencoded")))
        assertTrue(form.followRedirects)
        assertEquals(ApiRequestMethod.POST, CurlCommandParser.parse("curl $url -d ''")?.requestMethod)
        assertEquals("@file", CurlCommandParser.parse("curl $url --data-raw '@file'")?.requestBodyText)
        assertEquals("  ", CurlCommandParser.parse("curl $url -d '  '")?.requestBodyText)
    }

    @Test
    fun getAppendsRawAndEncodedDataBeforeFragmentWithoutReencodingTheUrl() {
        val request = requireNotNull(CurlCommandParser.parse(
            "curl '$url/a%2Fb?old=a%20b#fragment' -G -d 'a=x%2By&b=+' --data-urlencode 'c=한 #&%'"
        ))
        assertEquals(ApiRequestMethod.GET, request.requestMethod)
        assertEquals("$url/a%2Fb?old=a%20b&a=x%2By&b=+&c=%ED%95%9C+%23%26%25#fragment", request.requestUrl)
        assertEquals("", request.requestBodyText)
        assertEquals("$url?a=2", CurlCommandParser.parse("curl $url -G -d a=2")?.requestUrl)
        assertEquals("$url?a=2", CurlCommandParser.parse("curl '$url?' --get --data=a=2")?.requestUrl)
    }

    @Test
    fun credentialsAreNotTrimmedAndConflictsAreNeverOverwritten() {
        val encoded = Base64.getEncoder().encodeToString("alice: pass:word ".encodeToByteArray())
        for (option in listOf("-u 'alice: pass:word '", "--header='authorization: Basic $encoded'")) {
            val request = requireNotNull(CurlCommandParser.parse("curl $url $option"))
            assertEquals(ApiAuthorizationType.BASIC, request.authorizationType)
            assertEquals("alice", request.basicUsername)
            assertEquals(" pass:word ", request.basicPassword)
        }
        val manual = requireNotNull(CurlCommandParser.parse("curl $url -H 'AUTHORIZATION: Custom value'"))
        assertTrue(manual.hasAuthorizationHeader)
        assertFalse(ApiRequestTransport.hasValidHeaders(manual.copy(authorizationType = ApiAuthorizationType.BEARER)))
        assertFalse(ApiRequestTransport.hasValidHeaders(manual.copy(headers = manual.headers + ApiHeaderEntry("Authorization", "other"))))
        assertFalse(ApiRequestTransport.hasValidHeaders(manual.copy(headers = listOf(ApiHeaderEntry("X-Key", "")))))
    }

    @Test
    fun ambiguousIncompleteAndUnsupportedRequestsAreRejectedAsAWhole() {
        val invalid = listOf(
            "https://", "https://user:pass@example.invalid", "https://example.invalid:123456", "file:///tmp/file",
            "$url --next -d x=1 https://b.invalid", "$url https://b.invalid", "--url=$url --url $url",
            "$url -X HEAD", "$url --request=UNKNOWN -d a", "$url -X GET -d a", "$url -X", "$url -d",
            "$url -d 'unterminated", "$url --json \"open", "$url -d trailing\\", "$url --data @example.json",
            "$url --json @-", "$url --data-urlencode name@file", "$url --data-binary @file", "$url -F file=@file",
            "$url -G -d 'x=raw value'", "$url -G -d 'x=%GG'", "$url -G -d 'x=a#b'", "$url -k", "$url --proxy http://proxy.invalid",
            "$url; curl https://b.invalid", "$url\n-H 'X-Key: a'", "$url --data \"\$VALUE\"", "'$url?x=[1-3]'",
            "$url -u alice", "$url -u alice:one -H 'Authorization: Bearer other'", "$url -H 'Content-Type:'",
            "$url -H 'Accept-Encoding: gzip, br'", "$url -H 'x-http-method-override: POST'", "$url -H 'bad header: value'",
        )
        invalid.forEach { assertNull(it, CurlCommandParser.parse("curl $it")) }
    }
}
