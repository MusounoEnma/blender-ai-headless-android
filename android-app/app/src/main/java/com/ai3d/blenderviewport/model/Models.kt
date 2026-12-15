package com.ai3d.blenderviewport.model

enum class AiProvider(val displayName: String, val defaultBaseUrl: String, val defaultModel: String) {
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-2.5-flash"),
    OPENAI("OpenAI", "https://api.openai.com/v1", "gpt-4.1-mini"),
    ANTHROPIC("Anthropic Claude", "https://api.anthropic.com/v1", "claude-sonnet-4-20250514"),
    OPENAI_COMPATIBLE("OpenAI-Compatible (OpenRouter/Groq/Local)", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini")
}

data class ByokConfig(
    val provider: AiProvider = AiProvider.GEMINI,
    val apiKey: String = "",
    val baseUrl: String = AiProvider.GEMINI.defaultBaseUrl,
    val model: String = AiProvider.GEMINI.defaultModel
)

data class TunnelConfig(
    val mcpPort: Int = 8765,
    val mcpBearerToken: String = "blender-ai-secret",
    val tunnelToken: String = "",       // Optional: Cloudflare Zero Trust Named Tunnel token (free/custom domain)
    val customHostname: String = ""     // Optional: e.g. https://blender-mcp.yourdomain.eu.org
)

data class BlenderExecResult(
    val success: Boolean,
    val stdout: String,
    val stderr: String,
    val sceneSummaryJson: String = "{}",
    val glbUpdated: Boolean = false,
    val renderPath: String? = null
)

data class TunnelStatus(
    val running: Boolean = false,
    val publicUrl: String? = null,
    val lastLog: String = "Tunnel stopped"
)

enum class ChatRole {
    USER,
    ASSISTANT,
    MCP,
    ERROR,
    SYSTEM
}

data class ChatMessage(
    val id: Long = System.nanoTime(),
    val role: ChatRole,
    val title: String,
    val text: String,
    val script: String? = null,
    val glbUpdated: Boolean = false,
    val timestampMs: Long = System.currentTimeMillis()
)

data class McpExecutionEvent(
    val toolName: String,
    val summary: String,
    val script: String? = null,
    val success: Boolean,
    val stderr: String = "",
    val glbUpdated: Boolean = false,
    val renderPath: String? = null
)
