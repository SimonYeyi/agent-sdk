package io.github.yeyi.agent.config

import io.github.yeyi.agent.llm.ChatRequest
import io.github.yeyi.agent.llm.ChatResponse
import io.github.yeyi.agent.llm.ChatResponseEvent
import io.github.yeyi.agent.llm.LlmProvider
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame

class LlmProviderRegistryTest {

    private class StubProvider(override val name: String) : LlmProvider {
        override suspend fun chat(request: ChatRequest): ChatResponse = error("not used")
        override fun chatStream(request: ChatRequest): Flow<ChatResponseEvent> = emptyFlow()
    }

    @Test
    fun `register and getOrNull single provider`() {
        val registry = LlmProviderRegistry()
        val provider = StubProvider("gpt")

        registry.register(provider)

        assertSame(provider, registry.getOrNull("gpt"))
        assertSame(provider, registry.get("gpt"))
    }

    @Test
    fun `getOrNull returns null for non-existent name`() {
        val registry = LlmProviderRegistry()

        assertNull(registry.getOrNull("missing"))
    }

    @Test
    fun `get throws for non-existent name`() {
        val registry = LlmProviderRegistry()

        assertFailsWith<NoSuchElementException> { registry.get("missing") }
    }

    @Test
    fun `register multiple providers preserves order in all`() {
        val registry = LlmProviderRegistry()
        val a = StubProvider("a")
        val b = StubProvider("b")

        registry.register(a)
        registry.register(b)

        assertEquals(listOf(a, b), registry.all())
    }

    @Test
    fun `register duplicate name throws`() {
        val registry = LlmProviderRegistry()
        registry.register(StubProvider("dup"))

        assertFailsWith<IllegalArgumentException> {
            registry.register(StubProvider("dup"))
        }
    }

    @Test
    fun `register same instance is idempotent`() {
        val registry = LlmProviderRegistry()
        val provider = StubProvider("gpt")

        registry.register(provider)
        registry.register(provider)

        assertEquals(listOf(provider), registry.all())
    }

    @Test
    fun `unregister removes by name`() {
        val registry = LlmProviderRegistry()
        registry.register(StubProvider("gpt"))

        registry.unregister("gpt")

        assertNull(registry.getOrNull("gpt"))
    }

    @Test
    fun `unregister missing name is no-op`() {
        val registry = LlmProviderRegistry()
        val provider = StubProvider("gpt")
        registry.register(provider)

        registry.unregister("missing")

        assertEquals(listOf(provider), registry.all())
    }

    @Test
    fun `getDefault returns the first registered provider`() {
        val registry = LlmProviderRegistry()
        val a = StubProvider("a")
        val b = StubProvider("b")

        registry.register(a)
        registry.register(b)

        assertSame(a, registry.getDefault())
    }

    @Test
    fun `getDefault returns null for an empty registry`() {
        assertNull(LlmProviderRegistry().getDefault())
    }

    @Test
    fun `getDefault follows registration order across copy and unregister`() {
        val registry = LlmProviderRegistry()
        val a = StubProvider("a")
        val b = StubProvider("b")
        registry.register(a)
        registry.register(b)

        // copy 保序：默认仍是原来第一个
        assertSame(a, registry.copy().getDefault())

        // 摘掉当前默认，默认顺延到下一个
        registry.unregister("a")
        assertSame(b, registry.getDefault())
    }

    @Test
    fun `copy shares instances but keeps independent containers`() {
        val registry = LlmProviderRegistry()
        val provider = StubProvider("gpt")
        registry.register(provider)

        val copy = registry.copy()

        // 元素按引用共享，容器独立
        assertSame(provider, copy.getOrNull("gpt"))
        assertNotSame(registry, copy)

        copy.unregister("gpt")
        assertSame(provider, registry.getOrNull("gpt"))
        assertNull(copy.getOrNull("gpt"))
    }
}
