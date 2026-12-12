package com.tajchert.trefoil.core.protocol
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
class EffectRpcTest {
 @Test fun requestUsesEffectEnvelope() {
   val value = EffectRpc.request("7", "orchestration.subscribeShell", buildJsonObject {})
   assertEquals("Request", value.string("_tag")); assertEquals("7", value.string("id"))
   assertEquals(JsonArray(emptyList()), value["headers"]); assertFalse(value.containsKey("jsonrpc"))
 }
 @Test fun handlesBatchedChunkAndUnknownFields() {
   val frames = EffectRpc.decode("""[{"_tag":"Chunk","requestId":"7","values":[{"kind":"synchronized"}],"future":true},{"_tag":"Pong"}]""")
   assertEquals(2, frames.size); assertEquals("synchronized", frames[0].objects("values")[0].string("kind"))
 }
 @Test fun oversizedFrameNamesOnlyASingleResponse() {
   fun requestId(text: String) = try { EffectRpc.decode(text, maxChars = 40); null } catch (error: FrameTooLarge) { error.requestId ?: "none" }
   assertEquals("12", requestId("""{"_tag":"Chunk","requestId":"12","values":[{"kind":"snapshot","x":"${"a".repeat(64)}"}]}"""))
   assertEquals("9", requestId("""{"_tag":"Exit","requestId":"9","exit":{"_tag":"Success","value":"${"a".repeat(64)}"}}"""))
   // A batch, another order or another tag names no request.
   assertEquals("none", requestId("""[{"_tag":"Chunk","requestId":"12","values":[{"x":"${"a".repeat(64)}"}]}]"""))
   assertEquals("none", requestId("""{"requestId":"12","_tag":"Chunk","values":[{"x":"${"a".repeat(64)}"}]}"""))
   assertEquals("none", requestId("""{"_tag":"Defect","requestId":"12","defect":"${"a".repeat(64)}"}"""))
   assertNull(requestId("""{"_tag":"Pong"}"""))
 }
 @Test(expected = IllegalStateException::class) fun rejectsPrimitiveFrame() { EffectRpc.decode("1") }

 /** T3 `splitSocketFrame`: parts by UTF-8 size, never inside a surrogate pair; all but the last start with U+001E. */
 private fun split(frame: String, partBytes: Int): List<String> {
   val parts = mutableListOf<String>(); var start = 0; var bytes = 1; var index = 0
   while (index < frame.length) {
     val code = frame[index].code
     val pair = Character.isHighSurrogate(frame[index]) && index + 1 < frame.length && Character.isLowSurrogate(frame[index + 1])
     val size = if (pair) 4 else if (code < 0x80) 1 else if (code < 0x800) 2 else 3
     if (bytes + size > partBytes) { parts += "\u001e" + frame.substring(start, index); start = index; bytes = 1 }
     bytes += size; index += if (pair) 2 else 1
   }
   return parts + frame.substring(start)
 }
 @Test fun joinsFramePartsIncludingMultibyteTextAcrossPartBoundaries() {
   val text = "zażółć 🦊 漢字 ".repeat(40)
   val frame = """{"_tag":"Chunk","requestId":"3","values":[{"text":"$text"}]}"""
   val parts = split(frame, 16)
   assertTrue(parts.size > 20); assertTrue(parts.dropLast(1).all { it.startsWith("\u001e") }); assertFalse(parts.last().startsWith("\u001e"))
   val joiner = FramePartJoiner()
   parts.dropLast(1).forEach { assertNull("A part is held back", joiner.accept(it)) }
   val whole = joiner.accept(parts.last())!!
   assertEquals(frame, whole)
   assertEquals(text, EffectRpc.decode(whole).single().objects("values")[0].string("text"))
   // Unparted frames (old servers, small frames) pass through untouched, before and after a joined one.
   assertEquals("""{"_tag":"Pong"}""", joiner.accept("""{"_tag":"Pong"}"""))
 }
 @Test fun anOversizedPartedFrameFailsClosedAndItsRemainingPartsAreDropped() {
   val big = """{"_tag":"Chunk","requestId":"12","values":[{"x":"${"a".repeat(400)}"}]}"""
   val joiner = FramePartJoiner(maxChars = 200)
   val parts = split(big, 64)
   var failed: FrameTooLarge? = null
   for (part in parts) try { assertNull(joiner.accept(part)) } catch (error: FrameTooLarge) { assertNull("Fails once", failed); failed = error }
   assertEquals("Names its request, as an unparted frame would", "12", failed?.requestId)
   // The frame's tail was dropped, not buffered: the next frame decodes on its own.
   assertEquals("""{"_tag":"Pong"}""", joiner.accept("""{"_tag":"Pong"}"""))
   // A frame exactly at the limit still joins.
   val fits = """{"_tag":"Exit","requestId":"9","exit":{"_tag":"Success","value":"${"b".repeat(200 - 68)}"}}"""
   assertEquals(200, fits.length)
   val fitParts = split(fits, 50)
   fitParts.dropLast(1).forEach { assertNull(joiner.accept(it)) }
   assertEquals(fits, joiner.accept(fitParts.last()))
   // A last part that pushes the total over fails too, and leaves nothing behind.
   val over = split(fits.replace("\"value\":\"", "\"value\":\"bb"), 50)
   assertEquals(202, over.sumOf { it.removePrefix("\u001e").length })
   over.dropLast(1).forEach { joiner.accept(it) }
   assertEquals("9", assertThrows(FrameTooLarge::class.java) { joiner.accept(over.last()) }.requestId)
   assertEquals("""{"_tag":"Pong"}""", joiner.accept("""{"_tag":"Pong"}"""))
 }
 @Test fun resetDropsAPartialFrame() {
   val joiner = FramePartJoiner()
   assertNull(joiner.accept("\u001e{\"_tag\":\"Chunk\",\"requestId\":\"1\""))
   joiner.reset()
   assertEquals("""{"_tag":"Pong"}""", joiner.accept("""{"_tag":"Pong"}"""))
 }
 @Test fun chunkAcksBatchOnlyCountWindowedStreams() {
   assertEquals(1, ChunkAcks.resolve(null)); assertEquals(1, ChunkAcks.resolve(JsonPrimitive("4"))); assertEquals(1, ChunkAcks.resolve(JsonPrimitive(0)))
   assertEquals(2, ChunkAcks.resolve(JsonPrimitive(2))); assertEquals(4, ChunkAcks.resolve(JsonPrimitive(64)))
   val single = ChunkAcks()
   assertTrue((1..5).all { single.chunk("1") })
   val acks = ChunkAcks(4)
   acks.requested("1", "orchestration.subscribeShell"); acks.requested("2", "terminal.attach")
   assertEquals(listOf(false, false, false, true, false, false, false, true), (1..8).map { acks.chunk("1") })
   assertTrue("Byte-windowed streams stay 1-for-1", (1..5).all { acks.chunk("2") })
   assertEquals(listOf(false, false), (1..2).map { acks.chunk("1") })
   acks.ended("1")
   assertEquals("An ended stream starts over", listOf(false, false, false, true), (1..4).map { acks.chunk("1") })
   acks.ended("2")
   assertFalse("A forgotten terminal stream is count-windowed", acks.chunk("2"))
 }
}
