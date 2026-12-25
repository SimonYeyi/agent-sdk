package io.github.yeyi.agent.config

import kotlinx.serialization.json.Json
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AgentDefinitionTest {

    private val json = Json { prettyPrint = true }

    @Test
    fun `serialization with required fields only`() {
        val definition = AgentDefinition(
            name = "testAgent",
            persona = "You are a helpful assistant",
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "https://api.anthropic.com",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            )
        )

        val jsonStr = json.encodeToString(definition)
        assertNotNull(jsonStr)
        assert(jsonStr.contains("\"name\""))
        assert(jsonStr.contains("\"testAgent\""))
        assert(jsonStr.contains("\"persona\""))
        assert(jsonStr.contains("\"anthropic\""))
    }

    @Test
    fun `serialization with all fields`() {
        val definition = AgentDefinition(
            name = "smartHome",
            version = 1,
            persona = "智能家居助手",
            instructions = "回答要简明扼要",
            provider = AgentDefinition.LlmProvider.Defined.OpenAi(
                name = "openai",
                baseUrl = "https://api.openai.com",
                model = "gpt-4",
                apiKey = "sk-openai"
            ),
            maxIterations = 30,
            maxMemoryRounds = 30,
            tools = listOf("getWeather", "controlTV"),
            toolsets = listOf("iotToolset"),
            skillBundles = listOf(AgentDefinition.SkillBundle.Ref("weatherSkill")),
            subagents = listOf("helpSubagent"),
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "filesystem",
                    description = "文件系统操作",
                    transport = AgentDefinition.Mcp.Transport.Stdio(
                        command = "npx",
                        args = listOf("-y", "@modelcontextprotocol/server-filesystem", "/tmp")
                    )
                )
            )
        )

        val jsonStr = json.encodeToString(definition)
        val decoded = json.decodeFromString<AgentDefinition>(jsonStr)

        assertEquals("smartHome", decoded.name)
        assertEquals(1, decoded.version)
        assertEquals("智能家居助手", decoded.persona)
        assertEquals("回答要简明扼要", decoded.instructions)
        assertTrue(decoded.provider is AgentDefinition.LlmProvider.Defined.OpenAi)
        assertEquals(30, decoded.maxIterations)
        assertEquals(listOf("getWeather", "controlTV"), decoded.tools)
        assertEquals(listOf("iotToolset"), decoded.toolsets)
        assertEquals(listOf(AgentDefinition.SkillBundle.Ref("weatherSkill")), decoded.skillBundles)
        assertEquals(listOf("helpSubagent"), decoded.subagents)
        assertEquals(1, decoded.mcps?.size)
        assertEquals("filesystem", decoded.mcps!![0].name)

        // Verify JSON format: discriminator should be "type": "stdio" (lowercase)
        assertTrue(jsonStr.contains("\"type\": \"stdio\""), "Expected lowercase 'stdio' discriminator")
    }

    @Test
    fun `full AgentDefinition JSON format with Http transport`() {
        val definition = AgentDefinition(
            name = "httpAgent",
            persona = "HTTP Agent",
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "https://api.anthropic.com",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            ),
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "remoteMcp",
                    description = "Remote MCP",
                    transport = AgentDefinition.Mcp.Transport.Http(
                        url = "https://mcp.example.com",
                        headers = mapOf("Authorization" to "Bearer token")
                    )
                )
            )
        )

        val jsonStr = json.encodeToString(definition)
        val decoded = json.decodeFromString<AgentDefinition>(jsonStr)

        assertEquals("httpAgent", decoded.name)
        assertEquals(1, decoded.mcps?.size)
        assertEquals("remoteMcp", decoded.mcps!![0].name)

        // Verify JSON format: discriminator should be "type": "http" (lowercase)
        assertTrue(jsonStr.contains("\"type\": \"http\""), "Expected lowercase 'http' discriminator")
        assertTrue(jsonStr.contains("\"url\": \"https://mcp.example.com\""))
        assertTrue(jsonStr.contains("\"Authorization\": \"Bearer token\""))
    }

    @Test
    fun `complete AgentDefinition JSON template structure`() {
        val definition = AgentDefinition(
            name = "completeAgent",
            version = 2,
            persona = "Test persona",
            provider = AgentDefinition.LlmProvider.Defined.OpenAi(
                name = "openai",
                baseUrl = "https://api.openai.com",
                model = "gpt-4",
                apiKey = "sk-complete"
            ),
            maxIterations = 50,
            maxMemoryRounds = 40,
            tools = listOf("tool1", "tool2"),
            toolsets = listOf("toolset1"),
            skillBundles = listOf(AgentDefinition.SkillBundle.Ref("skill1")),
            subagents = listOf("subagent1"),
            mcps = listOf(
                AgentDefinition.Mcp.Defined(
                    name = "stdioMcp",
                    description = "Stdio MCP",
                    transport = AgentDefinition.Mcp.Transport.Stdio(
                        command = "npx",
                        args = listOf("-y", "server"),
                        env = mapOf("KEY" to "value")
                    )
                ),
                AgentDefinition.Mcp.Defined(
                    name = "httpMcp",
                    description = "HTTP MCP",
                    transport = AgentDefinition.Mcp.Transport.Http(
                        url = "https://example.com",
                        headers = mapOf("Auth" to "Bearer abc")
                    )
                )
            )
        )

        val jsonStr = json.encodeToString(definition)

        // Verify complete JSON structure
        assertTrue(jsonStr.contains("\"name\": \"completeAgent\""))
        assertTrue(jsonStr.contains("\"version\": 2"))
        assertTrue(jsonStr.contains("\"persona\": \"Test persona\""))
        assertTrue(jsonStr.contains("\"type\": \"openai\""))
        assertTrue(jsonStr.contains("\"baseUrl\": \"https://api.openai.com\""))
        assertTrue(jsonStr.contains("\"model\": \"gpt-4\""))
        assertTrue(jsonStr.contains("\"apiKey\": \"sk-complete\""))
        assertTrue(jsonStr.contains("\"maxIterations\": 50"))
        assertTrue(jsonStr.contains("\"maxMemoryRounds\": 40"))
        assertTrue(jsonStr.contains("\"tools\": ["))
        assertTrue(jsonStr.contains("\"tool1\""))
        assertTrue(jsonStr.contains("\"tool2\""))
        assertTrue(jsonStr.contains("\"toolsets\": ["))
        assertTrue(jsonStr.contains("\"toolset1\""))
        assertTrue(jsonStr.contains("\"skillBundles\": ["))
        assertTrue(jsonStr.contains("\"skill1\""))
        assertTrue(jsonStr.contains("\"subagents\": ["))
        assertTrue(jsonStr.contains("\"subagent1\""))
        assertTrue(jsonStr.contains("\"mcps\": ["))

        // Verify Stdio transport: "type": "stdio" (lowercase)
        assertTrue(jsonStr.contains("\"type\": \"stdio\""), "Expected 'stdio' discriminator")
        assertTrue(jsonStr.contains("\"command\": \"npx\""))
        assertTrue(jsonStr.contains("\"args\": ["))
        assertTrue(jsonStr.contains("\"-y\""))
        assertTrue(jsonStr.contains("\"server\""))
        assertTrue(jsonStr.contains("\"env\": {"))
        assertTrue(jsonStr.contains("\"KEY\": \"value\""))

        // Verify Http transport: "type": "http" (lowercase)
        assertTrue(jsonStr.contains("\"type\": \"http\""), "Expected 'http' discriminator")
        assertTrue(jsonStr.contains("\"url\": \"https://example.com\""))
        assertTrue(jsonStr.contains("\"Auth\": \"Bearer abc\""))
    }

    @Test
    fun `null semantics for tools toolsets skills subagents`() {
        val definition = AgentDefinition(
            name = "testAgent",
            persona = "Test persona",
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "https://api.anthropic.com",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            ),
            tools = null,
            toolsets = null,
            skillBundles = null,
            subagents = null
        )

        assertEquals(null, definition.tools)
        assertEquals(null, definition.toolsets)
        assertEquals(null, definition.skillBundles)
        assertEquals(null, definition.subagents)

        val jsonStr = json.encodeToString(definition)
        val decoded = json.decodeFromString<AgentDefinition>(jsonStr)
        assertEquals(null, decoded.tools)
        assertEquals(null, decoded.toolsets)
        assertEquals(null, decoded.skillBundles)
        assertEquals(null, decoded.subagents)
    }

    @Test
    fun `empty list semantics`() {
        val definition = AgentDefinition(
            name = "testAgent",
            persona = "Test persona",
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "https://api.anthropic.com",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            ),
            tools = emptyList(),
            toolsets = emptyList(),
            skillBundles = emptyList(),
            subagents = emptyList()
        )

        assertEquals(emptyList<String>(), definition.tools)
        assertEquals(emptyList<String>(), definition.toolsets)
        assertEquals(emptyList<AgentDefinition.SkillBundle>(), definition.skillBundles)
        assertEquals(emptyList<String>(), definition.subagents)
    }

    @Test
    fun `Mcp transport Stdio serialization`() {
        val mcp: AgentDefinition.Mcp = AgentDefinition.Mcp.Defined(
            name = "stdioMcp",
            description = "Stdio MCP",
            transport = AgentDefinition.Mcp.Transport.Stdio(
                command = "node",
                args = listOf("--version"),
                env = mapOf("NODE_ENV" to "test")
            )
        )

        val jsonStr = json.encodeToString(mcp)
        val decoded = json.decodeFromString<AgentDefinition.Mcp>(jsonStr)

        assertEquals("stdioMcp", decoded.name)
        assertTrue(jsonStr.contains("\"type\": \"stdio\""), "Expected 'stdio' discriminator, got: $jsonStr")
        val transport = (decoded as AgentDefinition.Mcp.Defined).transport as AgentDefinition.Mcp.Transport.Stdio
        assertEquals("node", transport.command)
        assertEquals(listOf("--version"), transport.args)
        assertEquals(mapOf("NODE_ENV" to "test"), transport.env)
    }

    @Test
    fun `Mcp transport Http serialization`() {
        val mcp: AgentDefinition.Mcp = AgentDefinition.Mcp.Defined(
            name = "httpMcp",
            description = "HTTP MCP",
            transport = AgentDefinition.Mcp.Transport.Http(
                url = "https://mcp.example.com",
                headers = mapOf("Authorization" to "Bearer token")
            )
        )

        val jsonStr = json.encodeToString(mcp)
        val decoded = json.decodeFromString<AgentDefinition.Mcp>(jsonStr)

        assertEquals("httpMcp", decoded.name)
        assertTrue(jsonStr.contains("\"type\": \"http\""), "Expected 'http' discriminator, got: $jsonStr")
        val transport = (decoded as AgentDefinition.Mcp.Defined).transport as AgentDefinition.Mcp.Transport.Http
        assertEquals("https://mcp.example.com", transport.url)
        assertEquals(mapOf("Authorization" to "Bearer token"), transport.headers)
    }

    @Test
    fun `Mcp Ref serialization as plain string`() {
        val mcp: AgentDefinition.Mcp = AgentDefinition.Mcp.Ref("weather")

        val jsonStr = json.encodeToString(mcp)
        val decoded = json.decodeFromString<AgentDefinition.Mcp>(jsonStr)

        // 引用形态在 JSON 里就是字符串，不带 type 判别
        assertEquals("\"weather\"", jsonStr)
        assertEquals(AgentDefinition.Mcp.Ref("weather"), decoded)
    }

    @Test
    fun `SkillBundle Ref serialization as plain string`() {
        val bundle: AgentDefinition.SkillBundle = AgentDefinition.SkillBundle.Ref("cockpit")

        val jsonStr = json.encodeToString(bundle)
        val decoded = json.decodeFromString<AgentDefinition.SkillBundle>(jsonStr)

        // 引用形态在 JSON 里就是字符串
        assertEquals("\"cockpit\"", jsonStr)
        assertEquals(AgentDefinition.SkillBundle.Ref("cockpit"), decoded)
    }

    @Test
    fun `SkillBundle Defined serialization as object`() {
        val bundle: AgentDefinition.SkillBundle = AgentDefinition.SkillBundle.Defined(
            name = "cockpit",
            path = "/skills/cockpit",
            skills = listOf("driving_mode", "rest_mode")
        )

        val jsonStr = json.encodeToString(bundle)
        val decoded = json.decodeFromString<AgentDefinition.SkillBundle>(jsonStr)

        assertEquals(bundle, decoded)
        assertTrue(jsonStr.contains("\"name\": \"cockpit\""))
        assertTrue(jsonStr.contains("\"path\": \"/skills/cockpit\""))
        assertTrue(jsonStr.contains("\"skills\": ["))
        assertTrue(jsonStr.contains("\"driving_mode\""))
    }

    @Test
    fun `SkillBundle Defined without skills whitelist omits it`() {
        val bundle = AgentDefinition.SkillBundle.Defined(
            name = "cockpit",
            path = "/skills/cockpit"
        )

        assertNull(bundle.skills)

        val jsonStr = json.encodeToString<AgentDefinition.SkillBundle>(bundle)
        assertFalse(jsonStr.contains("\"skills\""), "缺省 skills 白名单不写入 JSON")

        assertNull(json.decodeFromString<AgentDefinition.SkillBundle.Defined>(jsonStr).skills)
    }

    @Test
    fun `LlmProvider Ref serialization as plain string`() {
        val provider: AgentDefinition.LlmProvider = AgentDefinition.LlmProvider.Ref("my-gpt")

        val jsonStr = json.encodeToString(provider)
        val decoded = json.decodeFromString<AgentDefinition.LlmProvider>(jsonStr)

        // 引用形态在 JSON 里就是字符串，不带 type 判别
        assertEquals("\"my-gpt\"", jsonStr)
        assertEquals(AgentDefinition.LlmProvider.Ref("my-gpt"), decoded)
    }

    @Test
    fun `LlmProvider Ref with model serializes as name-dot-model string`() {
        val provider: AgentDefinition.LlmProvider = AgentDefinition.LlmProvider.Ref("my-gpt", "gpt-4.5-preview")

        val jsonStr = json.encodeToString(provider)
        val decoded = json.decodeFromString<AgentDefinition.LlmProvider>(jsonStr)

        // 引用 + 模型覆盖：序列化为 "name.model"，模型名本身可含点（按第一个点拆分）
        assertEquals("\"my-gpt.gpt-4.5-preview\"", jsonStr)
        assertEquals(AgentDefinition.LlmProvider.Ref("my-gpt", "gpt-4.5-preview"), decoded)
    }

    @Test
    fun `LlmProvider Ref with trailing dot fails deserialization`() {
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString<AgentDefinition.LlmProvider>("\"my-gpt.\"")
        }
    }

    @Test
    fun `LlmProvider Ref with empty model fails serialization`() {
        // 空串 model 序列化会产生 "name." 而无法反序列化还原，故与反序列化端一致 fail-fast
        assertFailsWith<IllegalArgumentException> {
            json.encodeToString<AgentDefinition.LlmProvider>(AgentDefinition.LlmProvider.Ref("my-gpt", ""))
        }
    }

    @Test
    fun `LlmProvider Ref with empty name round-trips`() {
        // 空 name 不做校验（合法性由 resolve 阶段把关），序列化/反序列化保持对称
        val ref = json.decodeFromString<AgentDefinition.LlmProvider>("\".b\"")
        assertEquals(AgentDefinition.LlmProvider.Ref("", "b"), ref)
        assertEquals("\".b\"", json.encodeToString(ref))
    }

    @Test
    fun `LlmProvider Ref with dot in name fails serialization`() {
        // 含点引用名序列化后无法无损还原（会被拆成 name+model），故 fail-fast
        assertFailsWith<IllegalArgumentException> {
            json.encodeToString<AgentDefinition.LlmProvider>(AgentDefinition.LlmProvider.Ref("my.provider", "gpt-4"))
        }
    }

    @Test
    fun `LlmProvider Defined OpenAi serialization with type discriminator`() {
        val provider: AgentDefinition.LlmProvider = AgentDefinition.LlmProvider.Defined.OpenAi(
            name = "my-gpt",
            baseUrl = "https://api.openai.com",
            model = "gpt-4",
            apiKey = "sk-test"
        )

        val jsonStr = json.encodeToString(provider)
        assertTrue(jsonStr.contains("\"type\": \"openai\""), "Expected 'openai' discriminator, got: $jsonStr")

        val decoded = json.decodeFromString<AgentDefinition.LlmProvider>(jsonStr)
        assertEquals(provider, decoded)
    }

    @Test
    fun `LlmProvider Defined Anthropic serialization with type discriminator`() {
        val provider: AgentDefinition.LlmProvider = AgentDefinition.LlmProvider.Defined.Anthropic(
            name = "claude",
            baseUrl = "https://api.anthropic.com",
            model = "claude-3-5-sonnet",
            apiKey = "sk-test"
        )

        val jsonStr = json.encodeToString(provider)
        assertTrue(jsonStr.contains("\"type\": \"anthropic\""), "Expected 'anthropic' discriminator, got: $jsonStr")

        val decoded = json.decodeFromString<AgentDefinition.LlmProvider>(jsonStr)
        assertEquals(provider, decoded)
    }

    @Test
    fun `LlmProvider Defined name containing dot fails deserialization`() {
        // Defined.name 会进全局 registry 被 Ref 引用，故序列化/反序列化时校验不含点
        val jsonStr = """{"type":"openai","name":"my.gpt","baseUrl":"https://api.openai.com","model":"gpt-4","apiKey":"sk-test"}"""
        assertFailsWith<IllegalArgumentException> {
            json.decodeFromString<AgentDefinition.LlmProvider>(jsonStr)
        }
    }

    @Test
    fun `LlmProvider Defined name containing dot fails serialization`() {
        val provider: AgentDefinition.LlmProvider = AgentDefinition.LlmProvider.Defined.OpenAi(
            name = "my.gpt",
            baseUrl = "https://api.openai.com",
            model = "gpt-4",
            apiKey = "sk-test"
        )
        assertFailsWith<IllegalArgumentException> {
            json.encodeToString(provider)
        }
    }

    @Test
    fun `full definition with LlmProvider Ref round trips`() {
        // Ref 是 provider 字段的合法形态：整定义序列化后 provider 字段就是纯字符串，
        // 解码后 Ref 名字保真
        val definition = AgentDefinition(
            name = "refAgent",
            persona = "Test persona",
            provider = AgentDefinition.LlmProvider.Ref("my-gpt"),
            tools = listOf("getWeather")
        )

        val jsonStr = json.encodeToString(definition)
        assertTrue(jsonStr.contains("\"provider\": \"my-gpt\""), "Expected string provider field, got: $jsonStr")

        val decoded = json.decodeFromString<AgentDefinition>(jsonStr)
        assertEquals(AgentDefinition.LlmProvider.Ref("my-gpt"), decoded.provider)
        assertEquals(listOf("getWeather"), decoded.tools)
    }

    @Test
    fun `provider defaults to null and round trips when omitted`() {
        val definition = AgentDefinition(name = "defaultAgent")
        assertNull(definition.provider)

        val jsonStr = json.encodeToString(definition)
        assertFalse(jsonStr.contains("\"provider\""), "缺省 provider 不写入 JSON")

        // 省略字段反序列化回来仍是 null（缺省 = runtime 全局表的默认）
        assertNull(json.decodeFromString<AgentDefinition>(jsonStr).provider)
    }

    @Test
    fun `default values`() {
        val definition = AgentDefinition(
            name = "testAgent",
            persona = "Test persona",
            provider = AgentDefinition.LlmProvider.Defined.Anthropic(
                name = "anthropic",
                baseUrl = "https://api.anthropic.com",
                model = "claude-3-5-sonnet",
                apiKey = "sk-test"
            )
        )

        assertEquals(0, definition.version)
        assertEquals(20, definition.maxIterations)
        assertEquals(20, definition.maxMemoryRounds)
        assertEquals(null, definition.mcps)
    }
}