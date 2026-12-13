import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.test.Test
import kotlin.test.assertEquals

class StreamChunkDesktopTest {

    private fun toolPart(messages: List<UIMessage>): UIMessagePart.Tool =
        messages.last().parts.filterIsInstance<UIMessagePart.Tool>().single()

    @Test
    fun repeatedToolNameDeltaDoesNotDouble() {
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.USER, parts = emptyList()))
        messages = handler.handle(messages, StreamChunk.ToolCallStart(id = "call-1", toolName = ""))
        // 部分服务每个分片都重复下发完整工具名，参数则逐片下发。
        messages = handler.handle(
            messages,
            StreamChunk.ToolCallDelta(id = "call-1", toolNameDelta = "search", inputDelta = "{\"q\":"),
        )
        messages = handler.handle(
            messages,
            StreamChunk.ToolCallDelta(id = "call-1", toolNameDelta = "search", inputDelta = "\"x\"}"),
        )
        val tool = toolPart(messages)
        assertEquals("search", tool.toolName)
        assertEquals("{\"q\":\"x\"}", tool.input)
    }

    @Test
    fun toolNameFromStartIsKeptAndInputAccumulates() {
        val handler = StreamChunkHandler()
        var messages = listOf(UIMessage(role = MessageRole.USER, parts = emptyList()))
        messages = handler.handle(messages, StreamChunk.ToolCallStart(id = "call-2", toolName = "fetch"))
        messages = handler.handle(
            messages,
            StreamChunk.ToolCallDelta(id = "call-2", toolNameDelta = "", inputDelta = "{\"url\":"),
        )
        messages = handler.handle(
            messages,
            StreamChunk.ToolCallDelta(id = "call-2", toolNameDelta = "", inputDelta = "\"a\"}"),
        )
        val tool = toolPart(messages)
        assertEquals("fetch", tool.toolName)
        assertEquals("{\"url\":\"a\"}", tool.input)
    }
}
