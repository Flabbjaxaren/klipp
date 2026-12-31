package se.gendut.klipp

import android.net.LocalSocket
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream

/** The bridge's JSON-RPC and its reading and writing of HTTP, over bytes in memory: nothing listens and nothing connects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75BridgeProtocolTest {
    @get:Rule val bridge = K75BridgeCalls()

    @Before fun setUp() = Str.init(RuntimeEnvironment.getApplication())

    /** A connection whose request is [request] and whose answers are kept. Never bound, never connected. */
    private class Memory(request: ByteArray) : LocalSocket() {
        val sent = ByteArrayOutputStream()
        var closed = false
        private val received = ByteArrayInputStream(request)
        override fun getInputStream(): InputStream = received
        override fun getOutputStream(): OutputStream = sent
        override fun close() { closed = true }
    }

    private class Answer(val code: Int, val headers: Map<String, String>, val body: String)

    private fun post(body: String, eol: String = "\r\n") =
        "POST /mcp HTTP/1.1${eol}Host: x${eol}CONTENT-LENGTH:  ${body.toByteArray().size} $eol$eol$body"

    private fun serve(request: String): Pair<Memory, List<Answer>> {
        val m = Memory(request.toByteArray())
        K75BridgeCalls.function("serve", LocalSocket::class.java).invoke(McpBridge, m)
        val bytes = m.sent.toByteArray()
        val out = ArrayList<Answer>()
        var at = 0
        while (at < bytes.size) {
            val rest = String(bytes, at, bytes.size - at, Charsets.ISO_8859_1)
            val head = rest.substringBefore("\r\n\r\n").split("\r\n")
            val headers = head.drop(1).associate { it.substringBefore(": ") to it.substringAfter(": ") }
            val from = at + rest.indexOf("\r\n\r\n") + 4
            val length = headers.getValue("Content-Length").toInt()
            out += Answer(head.first().split(' ')[1].toInt(), headers, String(bytes, from, length, Charsets.UTF_8))
            at = from + length
        }
        assertTrue("the connection is closed when the client is done", m.closed)
        return m to out
    }

    private fun ping(id: Any?) = k75Json("jsonrpc" to "2.0", "id" to id, "method" to "ping")

    // ---------------------------------------------------------------- JSON-RPC

    @Test fun initializeAnswersInTheClientsProtocolVersion() {
        val asked = bridge.rpc(k75Json("id" to "a1", "method" to "initialize", "params" to k75Json("protocolVersion" to "2024-11-05")))!!
        assertEquals("a1", asked.get("id"))
        assertEquals("2.0", asked.getString("jsonrpc"))
        assertEquals("2024-11-05", asked.getJSONObject("result").getString("protocolVersion"))
        val plain = bridge.rpc(k75Json("id" to 7, "method" to "initialize"))!!.getJSONObject("result")
        assertEquals("2025-06-18", plain.getString("protocolVersion"))
        assertEquals("klipp", plain.getJSONObject("serverInfo").getString("name"))
        assertEquals(0, plain.getJSONObject("capabilities").getJSONObject("tools").length())
        assertTrue(plain.getString("instructions").contains("engine_exec"))
    }

    @Test fun notificationsGetNoAnswerAndUnknownMethodsAnError() {
        assertNull(bridge.rpc(k75Json("method" to "notifications/initialized")))
        assertNull("not even an unknown one", bridge.rpc(k75Json("method" to "nonsense")))
        assertEquals(0, bridge.rpc(ping(3))!!.getJSONObject("result").length())
        assertTrue("an id of null is still a request", bridge.rpc(ping(null))!!.isNull("id"))
        for ((asked, named) in listOf(k75Json("id" to 4, "method" to "tools/remove") to "tools/remove", k75Json("id" to 4) to "")) {
            val r = bridge.rpc(asked)!!
            assertFalse(r.has("result"))
            assertEquals(4, r.getInt("id"))
            assertEquals(-32601, r.getJSONObject("error").getInt("code"))
            assertEquals("unknown method $named", r.getJSONObject("error").getString("message"))
        }
    }

    @Test fun everyListedToolHasASchemaThatNamesItsRequiredParameters() {
        val tools = bridge.rpc(k75Json("id" to 1, "method" to "tools/list"))!!.getJSONObject("result").getJSONArray("tools")
        val byName = (0 until tools.length()).map { tools.getJSONObject(it) }.associateBy { it.getString("name") }
        assertEquals("no name is used twice", tools.length(), byName.size)
        for ((name, t) in byName) {
            assertTrue(name, t.getString("description").isNotBlank())
            val schema = t.getJSONObject("inputSchema")
            assertEquals(name, "object", schema.getString("type"))
            val required = schema.getJSONArray("required")
            for (i in 0 until required.length()) assertTrue("$name: ${required.get(i)}", schema.getJSONObject("properties").has(required.getString(i)))
        }
        fun required(name: String) = byName.getValue(name).getJSONObject("inputSchema").getJSONArray("required").toString()
        assertEquals("""["command"]""", required("engine_exec"))
        assertEquals("""["x2","y2"]""", required("drag"))
        assertEquals("[]", required("timeline"))
        // the test points that can break saves and exports are never offered outside the test build
        val gated = listOf("export_latch", "continuous_audio", "meter_trace", "stall_test", "encoder_keys", "audio_timing", "analysis",
            "save_fault", "app_edit", "film_test")
        for (name in gated) assertEquals(name, BuildConfig.TEST_HOOKS, name in byName)
    }

    @Test fun aToolThatFailsAnswersWithItsErrorInsteadOfThrowing() {
        fun failure(name: String, vararg args: Pair<String, Any?>) = bridge.tool(name, *args).also { assertTrue(name, it.error) }.text
        assertEquals("IllegalStateException: no tool paint", failure("paint"))
        val unnamed = bridge.rpc(k75Json("id" to 1, "method" to "tools/call"))!!.getJSONObject("result")
        assertTrue(unnamed.getBoolean("isError"))
        assertEquals("IllegalStateException: no tool ", unnamed.getJSONArray("content").getJSONObject(0).getString("text"))
        // no editor: each tool says what is missing
        for (name in listOf("app_state", "select", "gpu_grade")) assertEquals(name, "IllegalStateException: the app isn't showing yet", failure(name))
        assertEquals("IllegalStateException: the app isn't showing yet", failure("set_playhead", "seconds" to 1))
        assertEquals("IllegalStateException: the app isn't showing yet", failure("grade", "op" to "get", "clip" to 1))
        for (name in listOf("timeline", "engine_commands", "render_diag")) assertEquals(name, "IllegalStateException: the engine isn't running (prototype mode)", failure(name))
        assertEquals("IllegalStateException: the engine isn't running (prototype mode)", failure("projects", "op" to "list"))
        assertEquals("IllegalStateException: the engine isn't running (prototype mode)", failure("import_files", "paths" to JSONArray()))
        assertEquals("IllegalStateException: no app", failure("set_mode", "mode" to "color"))
        for (name in listOf("ui_nodes", "screenshot")) assertEquals(name, "IllegalStateException: the app isn't open", failure(name))
        assertEquals("IllegalStateException: the app isn't open", failure("tap", "x" to 1, "y" to 1))
        assertEquals("IllegalStateException: the app isn't open", failure("pinch", "x" to 1, "y" to 1, "span1" to 10, "span2" to 20))
    }

    // ---------------------------------------------------------------- HTTP over memory

    @Test fun oneConnectionCarriesSeveralRequestsInOrder() {
        val named = k75Json("id" to 1, "method" to "initialize", "params" to k75Json("protocolVersion" to "åäö – 1")).toString()
        val (_, r) = serve(post(named) + "\r\n" + post("""{"method":"notifications/initialized"}""", eol = "\n") +
            "GET /mcp HTTP/1.1\r\n\r\n" + "DELETE /mcp HTTP/1.1\r\n\r\n" + post(ping("last").toString()))
        assertEquals(listOf(200, 202, 405, 200, 200), r.map { it.code })
        // (the length is in bytes: a letter of two bytes would otherwise cut the answer and move the next request)
        assertEquals("åäö – 1", JSONObject(r[0].body).getJSONObject("result").getString("protocolVersion"))
        assertEquals("application/json", r[0].headers["Content-Type"])
        for (k in 1..3) { assertEquals("", r[k].body); assertFalse("Content-Type" in r[k].headers) }
        assertEquals("last", JSONObject(r[4].body).getString("id"))
        assertTrue(r.all { it.headers["Connection"] == "keep-alive" })
    }

    @Test fun aBatchAnswersItsRequestsOnly() {
        val note = k75Json("method" to "notifications/progress")
        val (_, r) = serve(post(JSONArray(listOf(ping(1), note, ping(2))).toString()) + post(JSONArray(listOf(note, note)).toString()) + post("[]"))
        assertEquals(listOf(200, 202, 202), r.map { it.code })
        val both = JSONArray(r[0].body)
        assertEquals(listOf(1, 2), (0 until both.length()).map { both.getJSONObject(it).getInt("id") })
    }

    @Test fun damagedRequestsEndTheConnectionWithoutAnAnswer() {
        val whole = ping(1).toString()
        val cut = mapOf(
            "no bytes at all" to "",
            "cut in the request line" to "POST /mcp",
            "cut in the headers" to "POST /mcp HTTP/1.1\r\nContent-Length: 5\r\n",
            "cut in the body" to "POST /mcp HTTP/1.1\r\nContent-Length: ${whole.length}\r\n\r\n${whole.take(9)}",
            "not JSON" to post("hello"),
            "no length" to "POST /mcp HTTP/1.1\r\n\r\n",
            "a batch of something else" to post("[1]"),
        )
        for ((what, request) in cut) assertEquals(what, 0, serve(request).second.size)
        // what was answered before the damage stands
        assertEquals(listOf(200), serve(post(whole) + post("{")).second.map { it.code })
        // a length that is no number counts as none
        assertEquals(listOf(405), serve("PUT / HTTP/1.1\r\nContent-Length: many\r\n\r\n").second.map { it.code })
    }

    // Unit tests of the handler only. Registration is checked separately through tools/list.
    @Test
    fun continuousAudioTogglesExportAndPreviewIndependently() {
        val c = se.gendut.klipp.engine.mix.ContinuousAudio
        val p = se.gendut.klipp.engine.mix.ContinuousPreview
        val export = c.export
        val preview = c.preview
        val revision = p.revision
        val state = p.lastState
        val method = K75BridgeCalls.function("continuousAudio", JSONObject::class.java)

        fun check(op: String, wantExport: Boolean, wantPreview: Boolean, wantRevision: Int) {
            val result = method.invoke(McpBridge, JSONObject().put("op", op)) as JSONArray
            val json = JSONObject(result.getJSONObject(0).getString("text"))
            assertEquals(op, wantExport, json.getBoolean("export"))
            assertEquals(op, wantPreview, json.getBoolean("preview"))
            assertEquals(op, state, json.getString("previewState"))
            assertEquals(op, wantExport, c.export)
            assertEquals(op, wantPreview, c.preview)
            assertEquals(op, wantRevision, p.revision)
        }

        try {
            c.export = false
            c.preview = false

            check("status", false, false, revision)
            check("on", true, false, revision)
            check("preview_on", true, true, revision + 1)
            check("off", false, true, revision + 1)
            check("status", false, true, revision + 1)
            check("on", true, true, revision + 1)
            check("preview_off", true, false, revision + 2)
            check("off", false, false, revision + 2)
        } finally {
            c.export = export
            c.preview = preview
            p.revision = revision
        }
    }

    @Test
    fun continuousAudioFailuresDoNotMutateState() {
        val c = se.gendut.klipp.engine.mix.ContinuousAudio
        val p = se.gendut.klipp.engine.mix.ContinuousPreview
        val export = c.export
        val preview = c.preview
        val revision = p.revision
        val state = p.lastState
        val method = K75BridgeCalls.function("continuousAudio", JSONObject::class.java)

        try {
            for (enabled in listOf(false, true)) {
                c.export = enabled
                c.preview = !enabled
                val before = p.revision

                for (op in listOf("unknown", "render")) {
                    val failure = org.junit.Assert.assertThrows(
                        java.lang.reflect.InvocationTargetException::class.java
                    ) {
                        method.invoke(McpBridge, JSONObject().put("op", op))
                    }
                    assertTrue(op, failure.cause is IllegalStateException)
                    if (op == "render") {
                        assertEquals("the engine isn't running (prototype mode)", failure.cause?.message)
                    } else {
                        assertEquals(
                            "op is on, off, preview_on, preview_off, status or render",
                            failure.cause?.message
                        )
                    }
                    assertEquals(op, enabled, c.export)
                    assertEquals(op, !enabled, c.preview)
                    assertEquals(op, before, p.revision)
                    assertEquals(op, state, p.lastState)
                }
            }
        } finally {
            c.export = export
            c.preview = preview
            p.revision = revision
        }
    }

    private fun trace(op: String, vararg args: Pair<String, Any?>): JSONArray =
        K75BridgeCalls.function("meterTrace", JSONObject::class.java)
            .invoke(McpBridge, k75Json("op" to op, *args)) as JSONArray

    private fun metered(block: () -> Unit) {
        val oldTrace = se.gendut.klipp.engine.Meters.trace
        val oldLog = se.gendut.klipp.engine.Meters.traceLog
        try { block() } finally {
            se.gendut.klipp.engine.Meters.trace = oldTrace
            se.gendut.klipp.engine.Meters.traceLog = oldLog
        }
    }

    private fun measure(
        blocks: List<Pair<Long, Float>>,
        vararg args: Pair<String, Any?>,
        log: List<LongArray> = emptyList(),
    ): JSONObject {
        lateinit var result: JSONObject
        metered {
            trace("start")
            se.gendut.klipp.engine.Meters.trace!!.addAll(blocks)
            se.gendut.klipp.engine.Meters.traceLog!!.addAll(log)
            result = JSONObject(trace("stop", *args).getJSONObject(0).getString("text"))
            assertNull(se.gendut.klipp.engine.Meters.trace)
            assertNull(se.gendut.klipp.engine.Meters.traceLog)
        }
        return result
    }

    private fun onsets(r: JSONObject) = r.getJSONArray("onsets").toString()

    @Test fun meterSortsByTimelineButLogsByArrival() {
        val log = listOf(
            longArrayOf(1_000_000_000, 0, 500_000), longArrayOf(1_002_000_000, 0, 0),
            longArrayOf(1_003_999_999, 2, 0), longArrayOf(1_004_000_000, 1, 30_000),
            longArrayOf(1_005_000_000, 1, 20_000), longArrayOf(1_006_000_000, 3, 0),
            longArrayOf(1_007_000_000, 4, 0),
        )
        val r = measure(listOf(500_000L to 1f, 0L to 1f, 10_000L to 1f), log = log)
        assertEquals(3, r.getInt("blocks"))
        assertEquals("[0,500000]", onsets(r))
        assertEquals(0L, r.getLong("first"))
        assertEquals(500_000L, r.getLong("last"))
        val runs = r.getJSONArray("log")
        assertEquals(
            listOf("0 ms: blocks 0–500 (2)", "3 ms: play", "4 ms: position 20–30",
                "6 ms: pause", "7 ms: flush"),
            List(runs.length()) { runs.getString(it) },
        )
        assertTrue(r.isNull("peaks"))
    }

    @Test fun meterNeedsMoreThanQuietTime() {
        val byDefault = listOf(0L to 1f, 150_000L to 1f, 300_001L to 1f)
        assertEquals("[0,300001]", onsets(measure(byDefault)))
        val custom = listOf(0L to 1f, 10_000L to 0f, 20_000L to 1f, 40_001L to 1f)
        assertEquals("[0,40001]", onsets(measure(custom, "quiet_ms" to 20)))
    }

    @Test fun meterThresholdIsInclusive() {
        val blocks = listOf(0L to 0.0999f, 200_000L to 0.1f, 400_000L to 0.5f)
        assertEquals("[200000,400000]", onsets(measure(blocks)))
        assertEquals("[400000]", onsets(measure(blocks, "threshold" to 0.5)))
    }

    @Test fun meterRoundsPeaksAndTruncatesTime() {
        val r = measure(listOf(1_999L to 0.123456f), "peaks" to true)
        val peak = r.getJSONArray("peaks").getJSONArray(0)
        assertEquals(1L, peak.getLong(0))
        assertEquals(0.1235, peak.getDouble(1), 1e-9)
    }

    @Test fun meterLogStopsAt400Rows() {
        val log = List(401) { longArrayOf(it * 1_000_000L, 2, 0) }
        val runs = measure(emptyList(), log = log).getJSONArray("log")
        assertEquals(400, runs.length())
        assertEquals("399 ms: play", runs.getString(399))
    }

    @Test fun meterEmptyMeasurement() {
        val r = measure(emptyList())
        assertEquals(0, r.getInt("blocks"))
        assertEquals("[]", onsets(r))
        assertEquals(-1L, r.getLong("first"))
        assertEquals(-1L, r.getLong("last"))
        assertEquals(0, r.getJSONArray("log").length())
    }

    @Test fun meterSecondStopFails() = metered {
        trace("start")
        trace("stop")
        val e = runCatching { trace("stop") }.exceptionOrNull()!!
        assertEquals("not tracing", (e.cause ?: e).message)
    }

    @Test fun onlyTheTestBuildLetsTheBridgeStartAMeasurement() = metered {
        assertEquals(BuildConfig.BUILD_TYPE == "designTest", BuildConfig.TEST_HOOKS)
        se.gendut.klipp.engine.Meters.trace = null
        val reply = bridge.tool("meter_trace", "op" to "start")
        if (BuildConfig.TEST_HOOKS) {
            assertFalse(reply.error)
            assertEquals("tracing", reply.text)
            assertEquals(0, bridge.tool("meter_trace", "op" to "stop").json.getInt("blocks"))
        } else {
            assertTrue(reply.error)
            assertTrue(reply.text.contains("no tool meter_trace"))
        }
        assertNull(se.gendut.klipp.engine.Meters.trace)
    }

    private val flac get() =
        java.io.File("src/test/resources/audio_timing/tone.flac").absolutePath

    private fun readTiming(vararg args: Pair<String, Any?>): JSONObject {
        val out = K75BridgeCalls.function("audioTiming", JSONObject::class.java)
            .invoke(McpBridge, k75Json(*args)) as JSONArray
        return JSONObject(out.getJSONObject(0).getString("text"))
    }

    private fun withActivity(block: (androidx.activity.ComponentActivity) -> Unit) {
        val c = org.robolectric.Robolectric
            .buildActivity(androidx.activity.ComponentActivity::class.java).setup()
        val old = McpBridge.activity
        try {
            McpBridge.activity = c.get()
            block(c.get())
        } finally {
            McpBridge.activity = old
            c.pause().stop().destroy()
        }
    }

    @Test fun bothReadsTheAskedStream() = withActivity {
        val control = readTiming("path" to flac, "by" to "media3")
        assertEquals("REGULAR", control.getString("verdict"))
        assertEquals(141, control.getInt("packets"))
        org.junit.Assert.assertNotEquals("FAILED",
            readTiming("path" to flac, "by" to "both").getString("verdict"))
        assertEquals("FAILED",
            readTiming("path" to flac, "by" to "both", "stream" to 1).getString("verdict"))
    }

    @Test fun toolPassesStreamOnlyInTheTestBuild() = withActivity {
        val r = bridge.tool("audio_timing", "path" to flac, "by" to "both", "stream" to 1)
        if (BuildConfig.TEST_HOOKS) {
            assertFalse(r.error)
            assertEquals("FAILED", r.json.getString("verdict"))
        } else {
            assertTrue(r.error)
            assertTrue(r.text.contains("no tool audio_timing"))
        }
    }

    @Test @Config(shadows = [K90GraphDeviceExtractor::class])
    fun aSecondDeviceStreamCanBeReadEvenWhenThePlayerOnlyFindsOne() = withActivity {
        val tape = K90GraphTape
        tape.reset()
        try {
            tape.formats = listOf(tape.format("video/avc"), tape.format("audio/raw"), tape.format("audio/raw"))
            tape.blocks = List(50) { K90GraphTape.Block(it * 10_000L, ByteArray(1920)) }
            assertEquals(50, readTiming("path" to flac, "stream" to 1).getInt("packets"))
            val second = readTiming("path" to flac, "by" to "both", "stream" to 1)
            assertEquals("UNCERTAIN", second.getString("verdict"))
            assertTrue(second.getString("why").contains("device:"))
            assertEquals("FAILED", readTiming("path" to flac, "by" to "both", "stream" to 2).getString("verdict"))
            assertEquals(3, tape.released.get())
        } finally {
            tape.reset()
        }
    }

    @Test fun cacheListingIsSorted() = withActivity { activity ->
        val dir = java.io.File(activity.cacheDir, "streams")
        assertTrue(dir.mkdirs())
        try {
            java.io.File(dir, "b").writeBytes(ByteArray(2))
            java.io.File(dir, "a").writeBytes(ByteArray(1))
            val out = K75BridgeCalls.function("audioTiming", JSONObject::class.java)
                .invoke(McpBridge, k75Json("path" to "cache")) as JSONArray
            val list = JSONArray(out.getJSONObject(0).getString("text"))
            assertEquals(2, list.length())
            assertEquals("a", list.getJSONObject(0).getString("name"))
            assertEquals(1L, list.getJSONObject(0).getLong("bytes"))
            assertEquals("b", list.getJSONObject(1).getString("name"))
        } finally {
            java.io.File(dir, "a").delete()
            java.io.File(dir, "b").delete()
            dir.delete()
        }
    }

    @Test fun noActivityIsAnError() {
        val old = McpBridge.activity
        try {
            McpBridge.activity = null
            val e = org.junit.Assert.assertThrows(
                java.lang.reflect.InvocationTargetException::class.java
            ) { readTiming("path" to "cache") }
            assertEquals("no activity", e.cause?.message)
        } finally {
            McpBridge.activity = old
        }
    }
}
