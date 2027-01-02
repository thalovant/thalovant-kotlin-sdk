package com.thalovant.sdk

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.measureTimeMillis
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.nio.file.Files
import okio.ByteString
import okhttp3.Response
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest

private const val CRYPTO_KEY = "0123456789abcdef"

class TransportTest {
    private lateinit var server: MockWebServer
    private val received = LinkedBlockingQueue<String>()
    private val serverSocket = AtomicReference<WebSocket>()
    private lateinit var stateDir: java.nio.file.Path
    private lateinit var serverSession: NoiseSession
    private val serverKey = ByteArray(32) { (it + 1).toByte() }
    private val helloPayload = buildJsonObject { put("node_id", "kotlin-test-hub"); put("pubkey", "test"); put("peer", "peer") }
    private val offer = ThalovantJson.parseToJsonElement("""{"max_protocol_version":3,"binarize":true,"encodings":["JSON-HEX"],"ciphers":["AES-GCM"],"noise":{"patterns":["XXpsk2"],"suites":["25519_ChaChaPoly_SHA256","25519_AESGCM_SHA256"]}}""").jsonObject
    private val psk by lazy { Noise.derivePsk("secret", "kotlin-test-hub") }

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        stateDir = Files.createTempDirectory("kotlin-noise-test")
        received.clear()
        serverSocket.set(null)
    }

    @AfterTest
    fun tearDown() {
        serverSocket.get()?.close(1000, null)
        server.shutdown()
        stateDir.toFile().deleteRecursively()
    }

    private fun startHub(hold: java.util.concurrent.CountDownLatch? = null) {
        repeat(2) { server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    private var exchange: NoiseHandshake? = null
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverSocket.set(webSocket)
                        check(hold?.await(5, TimeUnit.SECONDS) != false)
                        webSocket.send(hiveMessage("hello", helloPayload).toString())
                        webSocket.send(hiveMessage("shake", offer).toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val params = ThalovantJson.parseToJsonElement(text).jsonObject["payload"]!!.jsonObject["noise"]!!.jsonObject
                        if (exchange == null) {
                            val pattern = params["pattern"]!!.jsonPrimitive.content
                            val suite = params["suite"]!!.jsonPrimitive.content
                            exchange = NoiseHandshake(pattern, suite, psk, Noise.prologue(helloPayload, offer, "Noise_${pattern}_$suite"), serverKey, initiator = false)
                        }
                        val state = exchange!!
                        state.read(Noise.unhex(params["msg"]!!.jsonPrimitive.content))
                        if (!state.finished) webSocket.send(hiveMessage("shake", buildJsonObject { put("noise", buildJsonObject { put("msg", Noise.hex(state.write())) }) }).toString())
                        if (state.finished) serverSession = state.session()
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        val decoded = serverSession.decrypt(bytes.toByteArray()) ?: return
                        check(decoded.second)
                        received.add(decoded.first.toString(Charsets.UTF_8))
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        ) }
        server.start()
    }

    /**
     * A hub that completes the handshake and then refuses the client.
     *
     * This is what a contradicted TOFU pin looks like on the wire: the hub can
     * only judge this side's static key after reading the last handshake
     * message, so it accepts every byte of the handshake and then closes.
     * Nothing distinguishes it from a good connection except that nothing ever
     * comes back.
     *
     * [closeCode] is 1000 on purpose -- hivemind-core's abort path calls
     * `client.disconnect()`, whose default is a normal closure, so this
     * carries no hint at all that it was a refusal.
     */
    private fun startRefusingHub(closeCode: Int = 1000) {
        repeat(2) { server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    private var exchange: NoiseHandshake? = null
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverSocket.set(webSocket)
                        webSocket.send(hiveMessage("hello", helloPayload).toString())
                        webSocket.send(hiveMessage("shake", offer).toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val params = ThalovantJson.parseToJsonElement(text).jsonObject["payload"]!!.jsonObject["noise"]!!.jsonObject
                        if (exchange == null) {
                            val pattern = params["pattern"]!!.jsonPrimitive.content
                            val suite = params["suite"]!!.jsonPrimitive.content
                            exchange = NoiseHandshake(pattern, suite, psk, Noise.prologue(helloPayload, offer, "Noise_${pattern}_$suite"), serverKey, initiator = false)
                        }
                        val state = exchange!!
                        state.read(Noise.unhex(params["msg"]!!.jsonPrimitive.content))
                        if (!state.finished) webSocket.send(hiveMessage("shake", buildJsonObject { put("noise", buildJsonObject { put("msg", Noise.hex(state.write())) }) }).toString())
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                        // The client's encrypted HELLO. The hub has read its
                        // static key by now, does not like it, and hangs up.
                        webSocket.close(closeCode, null)
                    }

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(code, reason)
                    }
                },
            ),
        ) }
        server.start()
    }

    private fun identity(endpoint: String = "ws://${server.hostName}:${server.port}"): ThalovantIdentity = ThalovantIdentity(
        buildJsonObject {
            put("access_key", "access")
            put("password", "secret")
            put("crypto_key", CRYPTO_KEY)
            put("site_id", "site")
            put("default_master", endpoint)
        },
    )

    private fun awaitMessage(): String {
        val message = received.poll(5, TimeUnit.SECONDS)
        assertNotNull(message, "expected a message from the SDK within 5s")
        return message
    }

    @Test
    fun `endpoint replaces every authorization value and preserves query and fragment`() {
        val transport = HiveMindWssTransport(identity(
            "wss://hub.example/runtime?authorization=stale&route=a%2Fb&%61uthorization=older&route=x%2By#section",
        ))
        val endpoint = transport.endpoint
        assertTrue(endpoint.startsWith("wss://"))
        val parsed = ("http" + endpoint.substring(2)).toHttpUrl()
        assertEquals(listOf(transport.authorization), parsed.queryParameterValues("authorization"))
        assertEquals(listOf("a/b", "x+y"), parsed.queryParameterValues("route"))
        assertEquals("section", parsed.fragment)
        assertEquals("/runtime", parsed.encodedPath)
    }

    @Test
    fun `an upper-case WS master is dialled with a lower-case scheme`() {
        val transport = HiveMindWssTransport(identity("WSS://hub.example/runtime"))
        val endpoint = transport.endpoint
        assertTrue(endpoint.startsWith("wss://hub.example/runtime?"), endpoint)
        // Plain ws:// to another machine is dialled only when asked for.
        val plain = HiveMindWssTransport(identity("WS://hub.example"), allowCleartext = true)
        assertTrue(plain.endpoint.startsWith("ws://hub.example/?"), plain.endpoint)
    }

    private fun refusal(host: String): String =
        "Refusing ws:// to $host: the access key would travel unencrypted. " +
            "Use wss://, or set allowCleartext = true if you trust this network."

    @Test
    fun `ws to another machine is refused, and the message names the host and nothing else`() {
        val cases = listOf(
            "ws://hub.example/runtime?route=query-PRIVATE" to "hub.example",
            "WS://Hub.Example:5678" to "hub.example",
            "ws://192.168.1.20:5678" to "192.168.1.20",
            // What is dialled decides, not what the address looks like.
            "ws://127.0.0.1@hub.example/" to "hub.example",
            "ws://localhost.hub.example" to "localhost.hub.example",
            "ws://127.0.0.1.hub.example" to "127.0.0.1.hub.example",
            // Spellings a resolver may still take to this machine: refused, not guessed.
            "ws://127.1" to "127.1",
            "ws://0.0.0.0:5678" to "0.0.0.0",
            "ws://[::2]:5678" to "::2",
            "ws://[2001:DB8:0::7]:5678" to "2001:db8::7",
            // OkHttp would dial these as plain IPv4; the host is judged as written.
            "ws://[::ffff:127.0.0.1]:5678" to "::ffff:127.0.0.1",
            "ws://[::FFFF:7f00:1]/runtime" to "::ffff:7f00:1",
            "ws://[::ffff:192.168.1.20]:5678" to "::ffff:192.168.1.20",
            "ws://zoe:mot-PRIVATE@[::ffff:127.0.0.1]:5678" to "::ffff:127.0.0.1",
            "ws://%6cocalhost:5678" to "%6cocalhost",
        )
        for ((endpoint, host) in cases) {
            val transport = HiveMindWssTransport(identity(endpoint))
            assertFalse(transport.allowCleartext, endpoint)
            val error = assertFailsWith<ThalovantCleartextRefusedException>(endpoint) { transport.endpoint }
            assertEquals(host, error.host, endpoint)
            val message = error.message.orEmpty()
            assertEquals(refusal(host), message, endpoint)
            assertFalse(transport.authorization in message, endpoint)
            assertFalse("authorization=" in message, endpoint)
            assertFalse("PRIVATE" in message, endpoint)
        }
    }

    @Test
    fun `ws on this machine and every wss address need no opt-in`() {
        val cases = listOf(
            "ws://localhost:5678" to "ws://localhost:5678/?authorization=",
            "WS://LOCALHOST:5678/runtime" to "ws://localhost:5678/runtime?authorization=",
            "ws://127.0.0.1:5678" to "ws://127.0.0.1:5678/?authorization=",
            "ws://127.8.9.10" to "ws://127.8.9.10/?authorization=",
            "ws://[::1]:5678" to "ws://[::1]:5678/?authorization=",
            "ws://[0:0:0:0:0:0:0:1]:5678" to "ws://[::1]:5678/?authorization=",
            "ws://zoe@localhost:5678" to "ws://zoe@localhost:5678/?authorization=",
            "wss://hub.example" to "wss://hub.example/?authorization=",
            "wss://192.168.1.20:5678" to "wss://192.168.1.20:5678/?authorization=",
        )
        for ((endpoint, dialled) in cases) {
            val transport = HiveMindWssTransport(identity(endpoint))
            assertTrue(transport.endpoint.startsWith(dialled), endpoint)
        }
    }

    @Test
    fun `allowCleartext lets ws leave this machine, with a kept session id too`() {
        val plain = HiveMindWssTransport(identity("ws://hub.example/runtime"), allowCleartext = true)
        assertTrue(plain.allowCleartext)
        assertTrue(plain.endpoint.startsWith("ws://hub.example/runtime?authorization="))

        val kept = HiveMindWssTransport(identity("ws://192.168.1.20:5678"), hubSessionId = "kitchen", allowCleartext = true)
        assertEquals("kitchen", kept.hubSessionId)
        assertTrue(kept.endpoint.startsWith("ws://192.168.1.20:5678/?authorization="))

        // A kept session id alone changes nothing about the refusal.
        val refused = HiveMindWssTransport(identity("ws://192.168.1.20:5678"), hubSessionId = "kitchen")
        assertFalse(refused.allowCleartext)
        assertEquals(refusal("192.168.1.20"), assertFailsWith<ThalovantConnectionException> { refused.endpoint }.message)
    }

    @Test
    fun `the constructors from before allowCleartext still link, and refuse as before`() {
        val marker = Class.forName("kotlin.jvm.internal.DefaultConstructorMarker")
        val transport = HiveMindWssTransport::class.java
        // What Java calls, and what a class compiled against 0.13.0 names.
        val five = transport.getConstructor(
            ThalovantIdentity::class.java, String::class.java, OkHttpClient::class.java, HiveMindNoiseStore::class.java,
            Long::class.javaPrimitiveType,
        )
        assertFalse(five.isSynthetic, "a synthetic constructor is invisible to Java source")
        // The defaults bridge a Kotlin caller compiled against 0.13.0 calls.
        transport.getDeclaredConstructor(
            ThalovantIdentity::class.java, String::class.java, OkHttpClient::class.java, HiveMindNoiseStore::class.java,
            Long::class.javaPrimitiveType, Int::class.javaPrimitiveType, marker,
        )
        val made = five.newInstance(identity("ws://hub.example"), DEFAULT_USER_AGENT, null, HiveMindNoiseStore(stateDir), 0L)
        assertFalse(made.allowCleartext)
        assertFailsWith<ThalovantConnectionException> { made.endpoint }

        val client = ThalovantClient::class.java
        val seven = client.getConstructor(
            ThalovantIdentity::class.java, HiveMindRuntimeTransport::class.java, HubProtocol::class.java,
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, String::class.java, HiveMindNoiseStore::class.java,
        )
        assertFalse(seven.isSynthetic, "a synthetic constructor is invisible to Java source")
        client.getDeclaredConstructor(
            ThalovantIdentity::class.java, HiveMindRuntimeTransport::class.java, HubProtocol::class.java,
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType, String::class.java, HiveMindNoiseStore::class.java,
            Int::class.javaPrimitiveType, marker,
        )
    }

    @Test
    fun `loopback is localhost, 127 slash 8 in plain decimals and the IPv6 loopback`() {
        for (host in listOf("localhost", "127.0.0.1", "127.0.0.0", "127.8.9.10", "127.255.255.255", "::1")) {
            assertTrue(isLoopbackHubHost(host), host)
        }
        for (host in listOf(
            "", "hub.example", "localhost.hub.example", "localhost.", "128.0.0.1", "126.255.255.255", "0.0.0.0",
            "127.1", "127.0.0", "127.0.0.1.", "127.0.0.1.hub.example", "127.0.0.256", "127.0.0.01", "127.0.0.0x1",
            "1270.0.0.1", "::2", "::ffff:7f00:1", "fe80::1",
        )) {
            assertFalse(isLoopbackHubHost(host), host)
        }
    }

    @Test
    fun `connect refuses ws to another machine before anything is dialled`() = runBlocking {
        val dials = java.util.concurrent.atomic.AtomicInteger()
        val http = OkHttpClient.Builder().addInterceptor { _ ->
            dials.incrementAndGet()
            throw java.io.IOException("nothing is dialled in this test")
        }.build()
        val transport = HiveMindWssTransport(identity("ws://hub.example/runtime"), httpClient = http)
        try {
            val error = assertFailsWith<ThalovantConnectionException> { transport.connect(3000) }
            assertEquals(refusal("hub.example"), error.message)
            assertEquals(0, dials.get())
            assertFalse(transport.connected)
            // Refused before the attempt began: not left "connecting".
            assertEquals("idle", transport.connectionInfo.phase)
        } finally {
            transport.disconnect()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun `a client refuses ws to another machine unless it is built with allowCleartext`() = runBlocking {
        val store = HiveMindNoiseStore(stateDir)
        val refused = ThalovantClient(identity("ws://hub.example/runtime"), noiseStore = store)
        assertEquals(
            refusal("hub.example"),
            assertFailsWith<ThalovantCleartextRefusedException> { refused.connect(3000) }.message,
        )
        // A call that connects by itself says why too, and so does the doctor.
        assertEquals("hub.example", assertFailsWith<ThalovantCleartextRefusedException> { refused.ask("quelle heure est-il", 3000) }.host)
        assertEquals("hub.example", assertFailsWith<ThalovantCleartextRefusedException> { refused.healthcheck(3000) }.host)
        val report = refused.doctor(3000)
        assertFalse(report.ok)
        assertEquals(refusal("hub.example"), report.checks.single { it.name == "connect" }.detail)

        val allowed = ThalovantClient(identity("ws://hub.example/runtime"), noiseStore = store, allowCleartext = true)
        assertTrue((allowed.transport as HiveMindWssTransport).allowCleartext)
        val kept = ThalovantClient(identity("ws://hub.example/runtime"), noiseStore = store, hubSessionId = "kitchen", allowCleartext = true)
        val transport = kept.transport as HiveMindWssTransport
        assertTrue(transport.allowCleartext)
        assertEquals("kitchen", transport.hubSessionId)
        // Without the option, a kept session id still builds a transport that refuses.
        val plain = ThalovantClient(identity("ws://hub.example/runtime"), noiseStore = store, hubSessionId = "kitchen")
        assertFalse((plain.transport as HiveMindWssTransport).allowCleartext)
    }

    @Test
    fun `a redirect is not followed, so the key goes nowhere else`() = runBlocking {
        val elsewhere = MockWebServer()
        try {
            elsewhere.start()
            val target = "http://localhost:${elsewhere.port}/?authorization=synthetic-key"
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target))
            val transport = HiveMindWssTransport(identity(), httpClient = OkHttpClient(), noiseStore = HiveMindNoiseStore(stateDir))
            try {
                val error = assertFailsWith<ThalovantException> { transport.connect(5000) }
                assertFalse(error.stackTraceToString().contains("synthetic-key"))
            } finally {
                transport.disconnect()
            }
            assertEquals(1, server.requestCount)
            assertEquals(0, elsewhere.requestCount)
        } finally {
            elsewhere.shutdown()
        }
    }

    /** Names one proxy for every address, as a program's own selector or Android's Wi-Fi setting can. */
    private class OneProxy(port: Int) : ProxySelector() {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(InetAddress.getByName("localhost"), port))
        val asked = CopyOnWriteArrayList<String>()

        override fun select(uri: URI?): List<Proxy> {
            asked += uri.toString()
            return listOf(proxy)
        }

        override fun connectFailed(uri: URI?, address: SocketAddress?, error: IOException?) = Unit
    }

    /** Runs [block] with the system naming a proxy for every address, and puts the system's own selector back. */
    private fun withSystemProxy(block: suspend (proxy: MockWebServer, selector: OneProxy) -> Unit) {
        val before = ProxySelector.getDefault()
        val proxy = MockWebServer()
        try {
            proxy.start()
            val selector = OneProxy(proxy.port)
            ProxySelector.setDefault(selector)
            runBlocking { block(proxy, selector) }
        } finally {
            ProxySelector.setDefault(before)
            proxy.shutdown()
        }
    }

    @Test
    fun `a ws link to this machine never goes through the system's proxy`() {
        startHub()
        withSystemProxy { proxy, selector ->
            // A client built now inherits the selector, as the SDK's own does in a fresh program.
            val transport = HiveMindWssTransport(
                identity("ws://localhost:${server.port}"), httpClient = OkHttpClient(), noiseStore = HiveMindNoiseStore(stateDir),
            )
            try {
                transport.connect(5000)
                assertTrue(transport.handshakeComplete)
            } finally {
                transport.disconnect()
            }
            assertEquals(emptyList(), selector.asked.toList())
            assertEquals(0, proxy.requestCount)
        }
    }

    @Test
    fun `every other link keeps the proxy it had`() = withSystemProxy { proxy, selector ->
        val store = HiveMindNoiseStore(stateDir)
        suspend fun seenByProxy(endpoint: String, client: OkHttpClient, allowCleartext: Boolean = false): RecordedRequest {
            proxy.enqueue(MockResponse().setResponseCode(503))
            val transport = HiveMindWssTransport(identity(endpoint), httpClient = client, noiseStore = store, allowCleartext = allowCleartext)
            try {
                assertFailsWith<ThalovantException>(endpoint) { transport.connect(5000) }
            } finally {
                transport.disconnect()
            }
            return assertNotNull(proxy.takeRequest(5, TimeUnit.SECONDS), endpoint)
        }

        val allowed = seenByProxy("ws://hub.example/runtime", OkHttpClient(), allowCleartext = true)
        assertEquals("GET", allowed.method)
        assertEquals("hub.example", allowed.getHeader("Host"))
        // wss:// opens a tunnel: the proxy learns the host, never the address with the key.
        val secure = seenByProxy("wss://hub.example/runtime", OkHttpClient())
        assertEquals("CONNECT hub.example:443 HTTP/1.1", secure.requestLine)
        // A proxy the caller set by hand on its own client is the caller's choice.
        val chosen = seenByProxy("ws://localhost:5678", OkHttpClient.Builder().proxy(selector.proxy).build())
        assertEquals("localhost:5678", chosen.getHeader("Host"))
    }

    @Test
    fun `a session's run throws the refusal of a real client at once`() = runBlocking {
        val store = HiveMindNoiseStore(stateDir)
        // The ladder's first step is ten seconds: a retry would not fit in five.
        val session = HubSession(
            connect = { ThalovantClient(identity("ws://hub.example/runtime"), noiseStore = store).also { it.connect(3000) } },
            warm = false,
        )
        try {
            val refused = assertFailsWith<ThalovantCleartextRefusedException> {
                kotlinx.coroutines.withTimeout(5_000) { session.run() }
            }
            assertEquals("hub.example", refused.host)
        } finally {
            session.close()
        }
    }

    @Test
    fun `authorized query precedes a fragment on an endpoint without a query`() {
        val transport = HiveMindWssTransport(identity("wss://hub.example/runtime#section"))
        val parsed = ("http" + transport.endpoint.substring(2)).toHttpUrl()
        assertEquals(transport.authorization, parsed.queryParameter("authorization"))
        assertEquals("section", parsed.fragment)
    }

    @Test
    fun `connection failures do not expose authorized URLs through exception causes`() = runBlocking {
        val marker = "test-only-private-diagnostic"
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            throw java.io.IOException("$marker ${chain.request().url}")
        }.build()
        val transport = HiveMindWssTransport(identity("wss://hub.example/runtime"), httpClient = http)
        try {
            val error = assertFailsWith<ThalovantConnectionException> { transport.connect(3000) }
            for (diagnostic in listOf(error.stackTraceToString(), transport.lastError?.stackTraceToString().orEmpty(), transport.connectionInfo.toString())) {
                assertFalse(diagnostic.contains(marker))
                assertFalse(diagnostic.contains("authorization="))
                assertFalse(diagnostic.contains(transport.authorization))
            }
        } finally {
            transport.disconnect()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun `stale endpoint credentials cannot override the identity on the wire`() = runBlocking {
        startHub()
        val transport = HiveMindWssTransport(
            identity("ws://${server.hostName}:${server.port}/runtime?authorization=stale&route=kept"),
            noiseStore = HiveMindNoiseStore(stateDir),
        )
        try {
            transport.connect(5000)
            assertTrue(transport.handshakeComplete)
            val request = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(request)
            assertEquals(listOf(transport.authorization), request.requestUrl?.queryParameterValues("authorization"))
            assertEquals("kept", request.requestUrl?.queryParameter("route"))
        } finally {
            transport.disconnect()
        }
    }

    private fun sendBus(type: String, data: JsonObject, context: JsonObject) {
        val socket = serverSocket.get()
        assertNotNull(socket)
        val message = hiveMessage("bus", buildJsonObject { put("type", type); put("data", data); put("context", context) })
        for (frame in serverSession.encrypt(message.toString().toByteArray())) socket.send(ByteString.of(*frame))
    }

    @Test
    fun `authenticated callbacks release send lock and isolate listener failures`() = runBlocking {
        startHub()
        val transport = HiveMindWssTransport(identity(), noiseStore = HiveMindNoiseStore(stateDir))
        val observed = LinkedBlockingQueue<Boolean>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        transport.addBusListener { throw IllegalStateException("Application callback failed") }
        transport.addHiveMessageListener { throw IllegalStateException("Application frame callback failed") }
        transport.addHiveMessageListener {
            val result = executor.submit<Boolean> {
                runBlocking { transport.emitBus("callback.reply", EMPTY_JSON_OBJECT, EMPTY_JSON_OBJECT) }; true
            }
            observed.add(runCatching { result.get(2, TimeUnit.SECONDS) }.getOrDefault(false))
        }
        try {
            transport.connect()
            awaitMessage() // authenticated client hello
            sendBus("fixture", EMPTY_JSON_OBJECT, EMPTY_JSON_OBJECT)
            assertEquals(true, observed.poll(5, TimeUnit.SECONDS), "A callback must allow another thread to send")
            assertTrue(transport.connected && transport.handshakeComplete)
            assertEquals("callback.reply", ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject["payload"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        } finally { transport.disconnect(); executor.shutdownNow() }
    }

    @Test
    fun `queued connect deadline and cancellation never cancel the active socket`() = runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        startHub(release)
        val transport = HiveMindWssTransport(identity(), noiseStore = HiveMindNoiseStore(stateDir))
        val owner = async(Dispatchers.Default) { transport.connect(5000) }
        try {
            kotlinx.coroutines.withTimeout(2000) { while (serverSocket.get() == null) kotlinx.coroutines.delay(5) }
            val elapsed = measureTimeMillis {
                assertFailsWith<ThalovantConnectionException> { transport.connect(50) }
            }
            assertTrue(elapsed < 1000, "queued deadline must include admission wait")
            assertFailsWith<kotlinx.coroutines.TimeoutCancellationException> {
                kotlinx.coroutines.withTimeout(50) { transport.connect(5000) }
            }
            val cancelled = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { transport.connect(5000) }
            cancelled.cancel()
            assertFailsWith<kotlinx.coroutines.CancellationException> { cancelled.await() }
            assertTrue(!owner.isCompleted)
            release.countDown()
            owner.await()
            assertTrue(transport.connected && transport.handshakeComplete)
            assertEquals(1, server.requestCount)
        } finally { release.countDown(); transport.disconnect(); owner.cancel() }
    }

    @Test
    fun `connect performs Noise authentication and sends an encrypted hello`() = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 10)
        client.connect(5000)
        try {
            val hello = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            assertEquals("hello", hello["msg_type"]?.jsonPrimitive?.content)
            val payload = hello["payload"]?.jsonObject
            assertNotNull(payload)
            assertEquals("", payload["pubkey"]?.jsonPrimitive?.content)
            assertEquals("site", payload["site_id"]?.jsonPrimitive?.content)
            val sessionId = payload["session"]?.jsonObject?.get("session_id")?.jsonPrimitive?.content
            assertNotNull(sessionId)
            assertTrue(sessionId.startsWith("thalovant-kotlin-"))
            assertEquals(JsonArray(emptyList()), hello["route"])
            assertEquals(JsonNull, hello["node"])
            assertEquals(JsonNull, hello["target_site_id"])
            assertEquals(JsonNull, hello["target_pubkey"])
            assertEquals(JsonNull, hello["source_peer"])

            // The upgrade request authenticates with base64("<userAgent>:<accessKey>").
            val upgrade = server.takeRequest()
            val expected = Base64.getEncoder()
                .encodeToString("$DEFAULT_USER_AGENT:access".toByteArray())
            assertEquals(expected, upgrade.requestUrl?.queryParameter("authorization"))
            assertEquals(DEFAULT_USER_AGENT, upgrade.getHeader("User-Agent"))
        } finally {
            client.close()
        }
    }

    @Test
    fun `a hub that hangs up without accepting the client is reported, not reported ready`() = runBlocking {
        // The failure this exists for: hivemind-core pins a client's Noise
        // static key and aborts a handshake whose key contradicts it, which is
        // what a connection re-paired onto a reinstalled app or a second
        // handset always looks like. The abort closes the socket AFTER this
        // side has written its last handshake message -- so connect() used to
        // return success, the caller cleared its trouble banner, and the
        // socket died a few milliseconds later with nothing raised anywhere.
        // A phone in that state waits on its hub for ever.
        startRefusingHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 10)
        try {
            val refused = assertFailsWith<ThalovantIdentityException> { client.connect(5000) }
            // After XX, that close is the hub rejecting this client's own key
            // (0.9.1): still the refusal type callers catch, and it says what to do.
            assertIs<ThalovantClientKeyRejectedException>(refused)
            assertTrue(
                refused.message!!.contains("re-pair, or share the key folder"),
                "a refusal has to say the hub would not have this client, not that the network failed: ${'$'}{refused.message}",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `a hub that keeps the connection still gets one, within the window`(): Unit = runBlocking {
        // The other side of the same decision, and the cost of it. The
        // acceptance window is paid by every connection a hub is happy with,
        // so it has to let one through -- and inside connect()'s own deadline,
        // not by eating it.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 10)
        try {
            val elapsed = measureTimeMillis { client.connect(5000) }
            awaitMessage()
            assertTrue(
                elapsed < maxOf(DEFAULT_ACCEPTANCE_WINDOW_MS * 4, 3_000L),
                "a connection nobody refused waits the window once, not repeatedly: ${'$'}elapsed ms",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `a disconnect inside the acceptance window fails the connect it interrupts`(): Unit = runBlocking {
        // disconnect() moves the generation on before it closes the socket, so
        // the close that follows is ignored and only disconnect() itself can
        // end the window. When it did not, connect() sat out the window and
        // returned as if connected, on a transport that had been disconnected,
        // and ThalovantClient.connect() then reported a client it had just
        // been told to drop as connected (CodeRabbit on #41).
        startHub()
        val window = 20_000L
        val transport = HiveMindWssTransport(identity(), DEFAULT_USER_AGENT, null, HiveMindNoiseStore(stateDir), window)
        val connecting = async(Dispatchers.Default) { runCatching { transport.connect(60_000) } }
        // The client's encrypted HELLO: the handshake is done and the window has begun.
        awaitMessage()
        val elapsed = measureTimeMillis {
            transport.disconnect()
            val outcome = kotlinx.coroutines.withTimeout(10_000) { connecting.await() }
            // A drop, not a refusal: nobody refused this client.
            assertIs<ThalovantConnectionException>(outcome.exceptionOrNull(), "a disconnected transport must not connect: $outcome")
        }
        assertTrue(elapsed < window / 2, "connect() waited out the window after disconnect(): $elapsed ms")
        assertFalse(transport.connected && transport.handshakeComplete, "the transport still says it is connected")
    }

    @Test
    fun `ask sends an encrypted recognizer utterance and aggregates speak replies`(): Unit = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello

            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what time is it?", sessionId = "sess-1", requestId = "req-1") }
            }

            // awaitMessage decrypts the peer's authenticated binary Noise frame.
            val bus = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            assertEquals("bus", bus["msg_type"]?.jsonPrimitive?.content)
            val payload = bus["payload"]?.jsonObject
            assertNotNull(payload)
            assertEquals("recognizer_loop:utterance", payload["type"]?.jsonPrimitive?.content)
            val data = payload["data"]?.jsonObject
            assertNotNull(data)
            assertEquals(
                listOf("what time is it?"),
                data["utterances"]?.jsonArray?.map { it.jsonPrimitive.content },
            )
            assertEquals("en-us", data["lang"]?.jsonPrimitive?.content)
            val context = payload["context"]?.jsonObject
            assertNotNull(context)
            assertEquals("req-1", context["request_id"]?.jsonPrimitive?.content)
            assertEquals("req-1", context["thalovant_request_id"]?.jsonPrimitive?.content)
            val session = context["session"]?.jsonObject
            assertNotNull(session)
            assertEquals("sess-1", session["session_id"]?.jsonPrimitive?.content)
            assertEquals("site", session["site_id"]?.jsonPrimitive?.content)
            assertEquals("en-us", session["lang"]?.jsonPrimitive?.content)
            assertEquals("req-1", session["request_id"]?.jsonPrimitive?.content)

            // The hub replies over the bus with the same context correlation.
            sendBus("speak", buildJsonObject { put("utterance", "It is noon.") }, context)
            sendBus("ovos.utterance.handled", EMPTY_JSON_OBJECT, context)

            val result = reply.await().getOrThrow()
            assertEquals("It is noon.", result.text)
            assertTrue(result.ok)
            assertTrue(result.handled)
            assertEquals("req-1", result.requestId)
            assertEquals("sess-1", result.sessionId)
            assertEquals(listOf("speak", "ovos.utterance.handled"), result.events.map { it.name })
        } finally {
            client.close()
        }
    }

    @Test
    fun `ask ignores replies without matching correlation`(): Unit = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", sessionId = "sess-1", requestId = "req-1") }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val bus = ThalovantJson.parseToJsonElement(
                envelope.toString(),
            ).jsonObject
            val context = bus["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            sendBus(
                "speak",
                buildJsonObject { put("utterance", "Wrong session") },
                buildJsonObject { put("request_id", "other") },
            )
            sendBus("speak", buildJsonObject { put("utterance", "Missing context") }, EMPTY_JSON_OBJECT)
            sendBus("speak", buildJsonObject { put("utterance", "Right reply") }, context)
            sendBus("ovos.utterance.handled", EMPTY_JSON_OBJECT, context)

            val result = reply.await().getOrThrow()
            assertEquals("Right reply", result.text)
            assertEquals(2, result.events.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun `ask fails at once on a policy denial the hub cannot correlate`(): Unit = runBlocking {
        // hivemind-core builds hive.policy.denied with only source and
        // destination context (_send_denied), so it carries no request id.
        // The listener dropped every uncorrelated event, so the refusal was
        // discarded and the ask waited out its whole deadline instead --
        // production showed pairs of denials 13.4s apart behind "your hub did
        // not answer in time", about a message the hub had already refused
        // and said so.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val started = System.nanoTime()
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", timeoutMs = 10_000, sessionId = "sess-1", requestId = "req-1") }
            }
            awaitMessage() // the utterance

            sendBus(
                ThalovantEvents.POLICY_DENIED,
                buildJsonObject {
                    put("denied_type", ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE)
                    put("code", "acl_disallowed_type")
                    put("reason", "recognizer_loop:utterance not in allowed_types")
                },
                // No request id, exactly as the hub sends it.
                buildJsonObject { put("source", "hivemind-core") },
            )

            val error = reply.await().exceptionOrNull()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertNotNull(error)
            // The point is the speed: it must not have waited out the deadline.
            assertTrue(elapsedMs < 5_000, "took ${elapsedMs}ms; the denial should end the ask at once")
            assertTrue(
                error.toString().contains("recognizer_loop:utterance"),
                "the error should name the type the hub refused, got: $error",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `a spent quota arrives with the numbers behind it`(): Unit = runBlocking {
        // The hub sends which counter ran out, what it allows, how much was
        // used and when it resets. Dropping them leaves a caller able to say
        // only "refused", which is what an app told somebody who had simply
        // used up the day.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", timeoutMs = 10_000, sessionId = "sess-1", requestId = "req-1") }
            }
            awaitMessage() // the utterance

            sendBus(
                ThalovantEvents.POLICY_DENIED,
                buildJsonObject {
                    put("denied_type", ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE)
                    put("code", "intent_quota_exceeded")
                    put("reason", "daily intent quota exceeded")
                    put(
                        "data",
                        buildJsonObject {
                            put("period", "daily")
                            put("limit", 25)
                            put("used", 25)
                            put("reset_after", 7200)
                        },
                    )
                },
                buildJsonObject { put("source", "hivemind-core") },
            )

            val error = reply.await().exceptionOrNull()
            val denial = error as? ThalovantPolicyDeniedException
            assertNotNull(denial, "a quota refusal should arrive as a policy denial, got: $error")
            val quota = denial.quota
            assertNotNull(quota, "the quota numbers should survive the trip")
            assertEquals("daily", quota.period)
            assertEquals(25, quota.limit)
            assertEquals(25, quota.used)
            assertEquals(7200L, quota.resetAfterSeconds)
        } finally {
            client.close()
        }
    }

    @Test
    fun `an allow-list refusal carries no quota`(): Unit = runBlocking {
        // Only a quota refusal has quota numbers; inventing them for an
        // allow-list denial would have an app offering an upgrade for a
        // message type nobody had granted.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", timeoutMs = 10_000, sessionId = "sess-1", requestId = "req-1") }
            }
            awaitMessage()
            sendBus(
                ThalovantEvents.POLICY_DENIED,
                buildJsonObject {
                    put("denied_type", ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE)
                    put("code", "acl_disallowed_type")
                    put("reason", "recognizer_loop:utterance not in allowed_types")
                },
                buildJsonObject { put("source", "hivemind-core") },
            )
            val denial = reply.await().exceptionOrNull() as? ThalovantPolicyDeniedException
            assertNotNull(denial)
            assertEquals(null, denial.quota)
        } finally {
            client.close()
        }
    }

    @Test
    fun `an intent nothing handles is not reported as a failure`(): Unit = runBlocking {
        // The hub understood and has no skill for it. Flattened into a bare
        // runtime error, a caller could only say something went wrong, and an
        // app told somebody their hub "would not do that" about a question it
        // simply cannot answer.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 0)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("play me a song", timeoutMs = 10_000, sessionId = "sess-1", requestId = "req-1") }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val context = envelope["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            sendBus(ThalovantEvents.INTENT_UNMATCHED, EMPTY_JSON_OBJECT, context)

            val error = reply.await().exceptionOrNull()
            assertTrue(
                error is ThalovantUnansweredException,
                "an unmatched intent should be its own thing, got: $error",
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun `ask still ignores an uncorrelated denial for another type`(): Unit = runBlocking {
        // The gate is relaxed for this ask's own type, not for every denial:
        // a refusal of something else in flight on the same connection must
        // not fail a question that is still perfectly good.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", sessionId = "sess-1", requestId = "req-1") }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val context = envelope["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            sendBus(
                ThalovantEvents.POLICY_DENIED,
                buildJsonObject { put("denied_type", "ovos.skills.fallback.list") },
                buildJsonObject { put("source", "hivemind-core") },
            )
            sendBus("speak", buildJsonObject { put("utterance", "Right reply") }, context)
            sendBus("ovos.utterance.handled", EMPTY_JSON_OBJECT, context)

            assertEquals("Right reply", reply.await().getOrThrow().text)
        } finally {
            client.close()
        }
    }

    @Test
    fun `an uncorrelated denial fails no ask when two are in flight`(): Unit = runBlocking {
        // A denial names the type it refused and nothing that says which
        // message. With one ask in flight that is enough; with two it is a
        // guess, and a wrong guess ends a question the hub never refused. So
        // neither takes it: each is left to its own reply, or its own deadline.
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 250)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val first = async(Dispatchers.Default) {
                runCatching { client.ask("first", timeoutMs = 10_000, sessionId = "sess-1", requestId = "req-1") }
            }
            val firstContext = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject["payload"]
                ?.jsonObject?.get("context")?.jsonObject
            val second = async(Dispatchers.Default) {
                runCatching { client.ask("second", timeoutMs = 10_000, sessionId = "sess-2", requestId = "req-2") }
            }
            val secondContext = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject["payload"]
                ?.jsonObject?.get("context")?.jsonObject
            assertNotNull(firstContext); assertNotNull(secondContext)

            sendBus(
                ThalovantEvents.POLICY_DENIED,
                buildJsonObject {
                    put("denied_type", ThalovantEvents.RECOGNIZER_LOOP_UTTERANCE)
                    put("code", "intent_quota_exceeded")
                },
                buildJsonObject { put("source", "hivemind-core") },
            )
            // Both are still good questions, and both get their own answers.
            sendBus("speak", buildJsonObject { put("utterance", "First reply") }, firstContext)
            sendBus("ovos.utterance.handled", EMPTY_JSON_OBJECT, firstContext)
            sendBus("speak", buildJsonObject { put("utterance", "Second reply") }, secondContext)
            sendBus("ovos.utterance.handled", EMPTY_JSON_OBJECT, secondContext)

            assertEquals("First reply", first.await().getOrThrow().text)
            assertEquals("Second reply", second.await().getOrThrow().text)
        } finally {
            client.close()
        }
    }

    @Test
    fun `ask surfaces hive failures as runtime errors`(): Unit = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 0)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", requestId = "req-1") }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val context = ThalovantJson.parseToJsonElement(
                envelope.toString(),
            ).jsonObject["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            sendBus(
                "hive.query.timeout",
                buildJsonObject { put("utterance", "No answer before HiveMind timed out") },
                context,
            )

            val error = reply.await().exceptionOrNull()
            assertIs<ThalovantRuntimeException>(error)
            assertTrue("No answer before HiveMind timed out" in error.message.orEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun `intent miss with no fallback surfaces the failure after the empty-reply wait`(): Unit =
        assertIntentMissSurfacesWithoutFallback("ovos.intent.unmatched")

    @Test
    fun `legacy intent miss with no fallback surfaces the failure`(): Unit =
        assertIntentMissSurfacesWithoutFallback("complete_intent_failure")

    /**
     * An intent miss is a SOFT failure: it must not terminate the loop before the
     * empty-reply wait (a fallback skill may still answer). With no fallback, the
     * miss is surfaced as a [ThalovantRuntimeException] once the (here short)
     * empty-reply wait elapses -- bounded by emptyReplyWait, not the full timeout.
     */
    private fun assertIntentMissSurfacesWithoutFallback(eventName: String) = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 0)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", requestId = "req-1", emptyReplyWaitMs = 200) }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val context = ThalovantJson.parseToJsonElement(
                envelope.toString(),
            ).jsonObject["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            sendBus(eventName, buildJsonObject { put("utterance", "Sorry, I did not understand.") }, context)

            val result = reply.await()
            val error = result.exceptionOrNull()
            assertIs<ThalovantRuntimeException>(error, "an unrecovered intent miss must surface as a failure")
            assertTrue("Sorry, I did not understand." in error.message.orEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun `intent miss is recovered by a fallback reply`() = runBlocking {
        startHub()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS, replySettleMs = 0)
        client.connect(5000)
        try {
            awaitMessage() // hello
            val reply = async(Dispatchers.Default) {
                runCatching { client.ask("what is up?", requestId = "req-1", emptyReplyWaitMs = 5000) }
            }
            val envelope = ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject
            val context = ThalovantJson.parseToJsonElement(
                envelope.toString(),
            ).jsonObject["payload"]?.jsonObject?.get("context")?.jsonObject
            assertNotNull(context)

            // Intent miss, then a fallback skill answers.
            sendBus("ovos.intent.unmatched", buildJsonObject { put("utterance", "no match") }, context)
            sendBus("speak", buildJsonObject { put("utterance", "Here is a fallback answer.") }, context)
            sendBus("ovos.utterance.handled", buildJsonObject { }, context)

            val result = reply.await()
            val value = result.getOrThrow()
            assertTrue(value.ok, "a fallback reply recovers the turn")
            assertEquals("Here is a fallback answer.", value.text)
        } finally {
            client.close()
        }
    }

    @Test
    fun `same client reconnect clears cipher counters and preserves static identity`() = runBlocking {
        startHub()
        val store = HiveMindNoiseStore(stateDir)
        val client = ThalovantClient(identity(), noiseStore = store)
        client.connect(5000)
        awaitMessage()
        val originalKey = store.staticKey()
        client.close()
        client.connect(5000)
        try {
            assertEquals("hello", ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject["msg_type"]!!.jsonPrimitive.content)
            assertTrue(originalKey.contentEquals(store.staticKey()))
            client.emit("test.reconnect")
            assertEquals("bus", ThalovantJson.parseToJsonElement(awaitMessage()).jsonObject["msg_type"]!!.jsonPrimitive.content)
        } finally { client.close() }
    }

    @Test
    fun `legacy offers cannot mark transport ready`() = runBlocking {
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverSocket.set(webSocket)
                webSocket.send("""{"msg_type":"shake","payload":{"preshared_key":true}}""")
            }
        }))
        server.start()
        val transport = HiveMindWssTransport(identity(), noiseStore = HiveMindNoiseStore(stateDir))
        assertFailsWith<ThalovantConnectionException> { transport.connect(5000) }
        assertTrue(!transport.connected && !transport.handshakeComplete)
        transport.disconnect()
    }

    @Test
    fun `client rejects unsupported protocols in this release`() {
        server.start()
        val identity = identity()
        assertFailsWith<ThalovantUnsupportedProtocolException> {
            ThalovantClient(identity, protocol = HubProtocol.MQTT)
        }
        assertFailsWith<ThalovantUnsupportedProtocolException> {
            ThalovantClient(identity, protocol = HubProtocol.HTTPS)
        }
    }

    @Test
    fun `client requires a WSS endpoint`() {
        server.start()
        val identity = ThalovantIdentity(
            buildJsonObject {
                put("access_key", "access")
                put("password", "secret")
                put("site_id", "site")
                put("default_master", "https://hub.example.com")
            },
        )
        assertFailsWith<ThalovantUnsupportedProtocolException> { ThalovantClient(identity) }
    }

    /**
     * A hub that refuses an access key closes with 1008 before the Noise
     * handshake. That is the exact shape of the production failure on
     * 2026-09-15: the phone was told "check this phone is online" for a
     * credential the hub had read and rejected.
     */
    @Test
    fun `a refused key is an identity failure, not a connection failure`() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(1008, "invalid api key")
                    }
                },
            ),
        )
        server.start()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS)
        val failure = assertFailsWith<ThalovantIdentityException> { runBlocking { client.connect() } }
        // The server's own words are never echoed back to the caller.
        assertFalse(failure.message.orEmpty().contains("invalid api key"))
        assertTrue(failure.message.orEmpty().contains("Pair this client"))
    }

    /** Any other early close still reads as a connection problem. */
    @Test
    fun `an ordinary early close is still a connection failure`() {
        server.enqueue(
            MockResponse().withWebSocketUpgrade(
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.close(1011, "internal error")
                    }
                },
            ),
        )
        server.start()
        val client = ThalovantClient(identity(), noiseStore = HiveMindNoiseStore(stateDir), protocol = HubProtocol.WSS)
        val failure = assertFailsWith<ThalovantConnectionException> { runBlocking { client.connect() } }
        assertTrue(failure.message.orEmpty().contains("1011"))
    }

}
