package se.gendut.klipp

import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.lang.reflect.Method
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** A JSON object of [pairs]; null is JSON's null. */
internal fun k75Json(vararg pairs: Pair<String, Any?>) = JSONObject().apply { for ((k, v) in pairs) put(k, v ?: JSONObject.NULL) }

internal class K75BridgeReply(val error: Boolean, val content: JSONArray) {
    val text: String get() = content.getJSONObject(0).getString("text")
    val json: JSONObject get() = JSONObject(text)
}

/**
 * Calls [McpBridge]'s own request handler as a function: no socket is opened and no server is started. The bridge has no
 * editor before each test and none after it.
 */
class K75BridgeCalls : ExternalResource() {
    override fun before() {
        // (an editor's state has texts of its own)
        Str.init(RuntimeEnvironment.getApplication())
        forget()
    }
    override fun after() = forget()

    private fun forget() {
        val nobody = EditorState(emptyList())
        McpBridge.attach(nobody, AppUi(), null)
        McpBridge.detach(nobody)
        McpBridge.activity = null
        McpBridge.playbackRef = null
    }

    /** One JSON-RPC message; null when the bridge has nothing to answer (a notification). */
    internal fun rpc(message: JSONObject): JSONObject? = HANDLE.invoke(McpBridge, message) as JSONObject?

    /** Tool [name] called on this thread. */
    internal fun tool(name: String, vararg args: Pair<String, Any?>): K75BridgeReply {
        val message = k75Json("jsonrpc" to "2.0", "id" to 1, "method" to "tools/call", "params" to k75Json("name" to name, "arguments" to k75Json(*args)))
        val result = checkNotNull(rpc(message)).getJSONObject("result")
        return K75BridgeReply(result.optBoolean("isError"), result.getJSONArray("content"))
    }

    /**
     * Tool [name] called on a connection's thread, as the bridge does it, while this thread runs the main looper and
     * [pump] (the controller's own queue) until the answer is there.
     */
    internal fun remote(name: String, vararg args: Pair<String, Any?>, pump: () -> Unit = {}): K75BridgeReply =
        onWorker(pump, name) { tool(name, *args) }

    internal fun <T> onWorker(pump: () -> Unit, name: String = "bridge", block: () -> T): T {
        val answer = FutureTask<T> { block() }
        Thread(answer, "k75-bridge-call").apply { isDaemon = true }.start()
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (!answer.isDone) {
            check(System.nanoTime() < limit) { "$name didn't answer in 30 s" }
            pump()
            shadowOf(Looper.getMainLooper()).idle()
            try { answer.get(2, TimeUnit.MILLISECONDS) } catch (_: TimeoutException) { /* it needs another turn */ }
        }
        return answer.get()
    }

    internal companion object {
        /** A private function of the bridge (one returning a Result has a suffix after '-' in its name). */
        fun function(name: String, vararg types: Class<*>): Method = McpBridge::class.java.declaredMethods
            .single { it.name.substringBefore('-') == name && it.parameterTypes.contentEquals(types) }.apply { isAccessible = true }

        private val HANDLE by lazy { function("handle", JSONObject::class.java) }
    }
}
