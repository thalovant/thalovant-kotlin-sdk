package com.thalovant.sdk

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

/**
 * thalovant-python-sdk 0.14.2 (`docs/0.14.2-porting.md`, and its follow-ups #124 and #126), as this SDK
 * acknowledges it. Item 3 (intercom) is not applicable here and item 4 (no transport cause) holds as is:
 * an unreachable API surfaces as OkHttp's own IOException, never wrapped in an SDK error that keeps it.
 */
class Parity0142Test {

    // 1. `detail` falls back to `message`, at the top and then inside an object `detail`.

    @Test
    fun `detail falls back to message`() {
        fun detailOf(body: String) = ThalovantApiException("refused", 409, body).detail
        assertEquals("Zoé is already speaking.", detailOf("""{"code":"intercom_urgent_busy","message":"Zoé is already speaking."}"""))
        assertEquals("Inside.", detailOf("""{"detail":{"code":"x","message":"Inside."}}"""))
        // A detail sentence still wins over a message.
        assertEquals("The detail.", detailOf("""{"detail":"The detail.","message":"The message."}"""))
        assertNull(detailOf("""{"message":"   "}"""))
    }

    // 2. `fields`: the top list wins even when it names nothing; only names, never values.

    @Test
    fun `fields follows the reference rule`() {
        fun fieldsOf(body: String) = ThalovantApiException("refused", 422, body).fields
        assertEquals(listOf("name", "port"), fieldsOf("""{"fields":["name",3,"port",null]}"""))
        assertEquals(emptyList(), fieldsOf("""{"fields":[],"detail":{"fields":["inner"]}}"""))
        assertEquals(listOf("inner"), fieldsOf("""{"detail":{"fields":["inner"]}}"""))
        assertEquals(emptyList(), fieldsOf("""{"detail":"no list"}"""))
        assertEquals(emptyList(), fieldsOf("not json"))
    }

    // 5. A native sign-in callback must reach the redirect URI's port (the scheme's default when none is written).

    @Test
    fun `a native sign-in callback on another port is not this attempt's`() {
        val begun = NativeSignIn.begin("app", "http://127.0.0.1:41234/cb")
        assertEquals("abc", begun.codeFrom("http://127.0.0.1:41234/cb?code=abc&state=${begun.state}"))
        assertNull(begun.codeFrom("http://127.0.0.1:41235/cb?code=abc&state=${begun.state}"))
        val https = NativeSignIn.begin("app", "https://app.example/cb")
        assertEquals("abc", https.codeFrom("https://app.example:443/cb?code=abc&state=${https.state}"))
        assertNull(https.codeFrom("https://app.example:8443/cb?code=abc&state=${https.state}"))
    }

    // 6. Redaction cuts only `user:password@`, keeps the host as written, and reads lenient spellings.

    @Test
    fun `redaction cuts only the userinfo and keeps the host as written`() {
        val cases = mapOf(
            "https://zoe:pw@host.example:99999/x" to "https://host.example:99999/x",
            "https://zoe:pw@:8443" to "https://:8443",
            "https://zoe:pw@[::1/x" to "https://[::1/x",
            "https://zoe:pw@[::1]:8443/x?q=a@b#f" to "https://[::1]:8443/x?q=a@b#f",
            "//zoe:pw@host.example/x" to "//host.example/x",
            "wss://a@b:c@host.example/" to "wss://host.example/",
            "wss://host.example" to "wss://host.example",
            "wss://host.example/path?next=//x:y@z" to "wss://host.example/path?next=//x:y@z",
            "not a url, zoe@host" to "not a url, zoe@host",
            // The copy without tabs and newlines only locates the credentials: the path's own newline
            // and the scheme's tab stay as written.
            "ht\ttps://zoe:pw@host.example/a\nb" to "ht\ttps://host.example/a\nb",
            "https://zoe:\tpw@host.example/a\nb" to "https://host.example/a\nb",
            // A tab after the `@` is not userinfo and stays; one before the user goes.
            "ht\ttps://zoe:pw@\thost.example/a\nb" to "ht\ttps://\thost.example/a\nb",
            "ht\ttps://\tzoe:pw@host.example" to "ht\ttps://host.example",
            // Leading control characters, which a URL reader strips, hide nothing and stay.
            "\u0000https://zoe:pw@host.example/x" to "\u0000https://host.example/x",
            "\u000Cwss://zoe:pw@host.example" to "\u000Cwss://host.example",
            "\u0000https:zoe:pw@host.example" to "\u0000https:host.example",
            "\u001F//zoe:pw@host.example" to "\u001F//host.example",
            "\u0000not a url, zoe@host" to "\u0000not a url, zoe@host",
            // A backslash ends the authority of a special scheme only.
            "https://zoe:pw@host.example\\path@x" to "https://host.example\\path@x",
            "mqtt://zoe:pw\\@host.example/x" to "mqtt://host.example/x",
            "mqtts://zoe:pw\\@host.example" to "mqtts://host.example",
            "mqtt:\\\\zoe:pw@host.example" to "mqtt:\\\\host.example",
            // No `://`: a path, not a URL.
            "C:\\Users\\zoe@example.com" to "C:\\Users\\zoe@example.com",
            // A special scheme needs no slash; any other scheme still needs one.
            "https:zoe:pw@host.example" to "https:host.example",
            "WSS:zoe:pw@host.example:8443/x?q=1" to "WSS:host.example:8443/x?q=1",
            "mqtt:zoe@example.com" to "mqtt:zoe@example.com",
            "https:host.example/a@b" to "https:host.example/a@b",
            "" to "",
        )
        for ((given, expected) in cases) assertEquals(expected, redactEndpointCredentials(given), given)
    }

    @Test
    fun `lenient URL spellings lose their credentials too`() {
        for (given in listOf(
            " https://zoe:sentinel-pw@host.example/x",
            "\thttps://zoe:sentinel-pw@host.example/x",
            "https:/zoe:sentinel-pw@host.example/x",
            "https:zoe:sentinel-pw@host.example/x",
            "https:\\\\zoe:sentinel-pw@host.example/x",
            "HTTPS://zoe:sentinel-pw@host.example/x",
            "ht\ttps://zoe:sentinel-pw@host.example/x",
        )) {
            val shown = redactEndpointCredentials(given)
            assertFalse("sentinel-pw" in shown, "$given -> $shown")
            assertFalse("zoe" in shown, "$given -> $shown")
            assertTrue("host.example" in shown, "$given -> $shown")
        }
    }

    @Test
    fun `an identity without secrets shows no userinfo of its hub URL`() {
        val identity = ThalovantIdentity.fromJson(
            """{"access_key":"k","password":"p","crypto_key":"c","site_id":"bridge",
               "default_master":"wss://zoe:LEAK-MASTER@home.example.com:99999","default_port":443}""",
        )
        val shown = identity.asJson(includeSecrets = false)
        assertEquals("wss://home.example.com:99999", shown["default_master"]!!.jsonPrimitive.content)
        assertFalse("LEAK-MASTER" in shown.toString())
        // With secrets, the identity is written back exactly.
        assertEquals("wss://zoe:LEAK-MASTER@home.example.com:99999", identity.asJson(includeSecrets = true)["default_master"]!!.jsonPrimitive.content)
    }

    @Test
    fun `an identity without secrets shows no login in its broker address`() {
        val identity = ThalovantIdentity.fromJson(
            """{"access_key":"k","password":"p","site_id":"s","default_master":"wss://hub.example",
               "mqtt":{"endpoint":"mqtts://zoe:LEAK@broker.example:8883","username":"zoe","password":"LEAK"}}""",
        )
        assertFalse("LEAK" in identity.asJson(includeSecrets = false).toString())
        assertEquals("mqtts://broker.example:8883", identity.mqtt!!.asJson()["endpoint"]!!.jsonPrimitive.content)
        assertEquals("mqtts://zoe:LEAK@broker.example:8883", identity.mqtt!!.asJson(includeSecrets = true)["endpoint"]!!.jsonPrimitive.content)
    }
}
