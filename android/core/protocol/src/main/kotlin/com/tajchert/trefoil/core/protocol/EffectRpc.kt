package com.tajchert.trefoil.core.protocol

import kotlinx.serialization.json.*

/** Effect 4.1.2 RpcMessage / RpcSerialization.layerJson; deliberately not JSON-RPC. */
object EffectRpc {
    val json = Json { ignoreUnknownKeys = true }
    fun request(id: String, tag: String, payload: JsonObject) = buildJsonObject {
        put("_tag", "Request"); put("id", id); put("tag", tag)
        put("payload", payload); put("headers", JsonArray(emptyList()))
    }
    fun signal(tag: String, id: String? = null) = buildJsonObject {
        put("_tag", tag); if (id != null) put("requestId", id)
    }
    /** Larger frames are never parsed (a phone would run out of memory); see [FrameTooLarge]. */
    const val MAX_FRAME_CHARS = 16 * 1024 * 1024
    // Effect encodes a response as `{"_tag":…,"requestId":…,…}`; only a single message is attributed, never a batch.
    private val singleResponse = Regex("""^\{"_tag":"(?:Chunk|Exit)","requestId":"([^"\\]{1,64})"""")
    internal fun requestIdOf(head: String): String? = singleResponse.find(head)?.groupValues?.get(1)
    fun decode(text: String, maxChars: Int = MAX_FRAME_CHARS): List<JsonObject> {
        if (text.length > maxChars) throw FrameTooLarge(requestIdOf(text.take(128)))
        return when (val value = json.parseToJsonElement(text)) {
            is JsonObject -> listOf(value)
            is JsonArray -> value.map { it.jsonObject }
            else -> error("Invalid RPC frame")
        }
    }
}
/**
 * Joins one socket's frame parts (T3 `packages/shared/src/socketFrameParts.ts`, asked for with `?frameParts=1`): every
 * part but the last starts with U+001E, which no JSON frame starts with. [accept] returns a whole frame, or null for a
 * held-back part. A frame whose parts pass [maxChars] fails closed as [FrameTooLarge] (naming its request as
 * [EffectRpc.decode] would) as soon as it does, and its remaining parts are dropped unbuffered. One joiner per socket;
 * not thread-safe.
 */
class FramePartJoiner(private val maxChars: Int = EffectRpc.MAX_FRAME_CHARS) {
    private val pending = StringBuilder()
    private var discarding = false
    fun accept(text: String): String? {
        val part = text.startsWith(PART_PREFIX)
        if (discarding) { if (!part) discarding = false; return null }
        if (!part && pending.isEmpty()) return text
        val size = if (part) text.length - 1 else text.length
        if (pending.length.toLong() + size > maxChars) {
            val start = if (part) 1 else 0
            val head = (pending.take(128).toString() + text.substring(start, minOf(text.length, start + 128))).take(128)
            reset(); discarding = part
            throw FrameTooLarge(EffectRpc.requestIdOf(head))
        }
        if (part) { pending.append(text, 1, text.length); return null }
        return pending.append(text).toString().also { reset() }
    }
    /** Drops a partial frame; a new socket or connection starts clean. */
    fun reset() { pending.setLength(0); pending.trimToSize(); discarding = false }
    companion object {
        const val QUERY_PARAM = "frameParts"
        private const val PART_PREFIX = '\u001e'
    }
}
/**
 * Client Acks under `?ackWindow=<n>` (T3 client-runtime `rpc/session.ts`): one Ack per [window] Chunks of a stream,
 * while the byte-windowed terminal streams stay 1-for-1. A window of 1 (the server did not advertise
 * `capabilities.wsAckWindow`) acks every Chunk, as before. One instance per socket; not thread-safe.
 */
class ChunkAcks(val window: Int = 1) {
    private val byteWindowed = HashSet<String>()
    private val unacked = HashMap<String, Int>()
    /** A request went out; byte-windowed streams are remembered. */
    fun requested(id: String, tag: String) { if (tag in BYTE_WINDOWED_STREAMS) byteWindowed += id }
    /** A Chunk of [id] arrived; true when an Ack for it goes out now. */
    fun chunk(id: String): Boolean {
        if (window <= 1 || id in byteWindowed) return true
        val count = (unacked[id] ?: 0) + 1
        if (count < window) { unacked[id] = count; return false }
        unacked[id] = 0; return true
    }
    /** The stream ended (Exit) or was interrupted. */
    fun ended(id: String) { byteWindowed -= id; unacked -= id }
    fun clear() { byteWindowed.clear(); unacked.clear() }
    companion object {
        const val QUERY_PARAM = "ackWindow"
        const val DEFAULT_WINDOW = 4
        /** T3 `SOCKET_BYTE_WINDOWED_STREAMS`. */
        val BYTE_WINDOWED_STREAMS = setOf("terminal.attach", "terminal.observe")
        /** T3 `resolveAckWindow`: the advertised `wsAckWindow` (an integer of at least 1) capped at [DEFAULT_WINDOW]; 1 when absent or malformed. */
        fun resolve(advertised: JsonElement?): Int {
            val value = (advertised as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return 1
            return value.coerceIn(1, DEFAULT_WINDOW.toLong()).toInt()
        }
    }
}
/** A frame over [EffectRpc.MAX_FRAME_CHARS], left unparsed; [requestId] names its request when it is one `Chunk` or `Exit`. */
class FrameTooLarge(val requestId: String?) : IllegalArgumentException("RPC frame too large")
fun JsonObject.string(key: String): String = (get(key) as? JsonPrimitive)?.contentOrNull.orEmpty()
fun JsonObject.obj(key: String): JsonObject = get(key) as? JsonObject ?: JsonObject(emptyMap())
fun JsonObject.objects(key: String): List<JsonObject> = (get(key) as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
