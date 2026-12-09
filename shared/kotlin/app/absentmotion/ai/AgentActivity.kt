package app.absentmotion.ai

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Shared live state for the small floating AI/MCP activity card. AiAgent
 * updates the action/thinking fields, GeminiClient replies add token usage,
 * and McpServer marks external tool calls so the card also appears when a
 * desktop agent drives the editor.
 */
object AgentActivity {
    var action by mutableStateOf("")
        private set
    var detail by mutableStateOf("")
        private set
    var thinking by mutableStateOf("")
        private set
    var provider by mutableStateOf("")
        private set
    var model by mutableStateOf("")
        private set
    var inputTokens by mutableLongStateOf(0L)
        private set
    var outputTokens by mutableLongStateOf(0L)
        private set
    var totalTokens by mutableLongStateOf(0L)
        private set
    var rounds by mutableIntStateOf(0)
        private set
    var mcpCalls by mutableIntStateOf(0)
        private set
    var mcpActive by mutableIntStateOf(0)
        private set
    var lastTool by mutableStateOf("")
        private set
    var visibleUntil by mutableLongStateOf(0L)
        private set

    val visible: Boolean get() = AiAgent.busy || mcpActive > 0 || System.currentTimeMillis() < visibleUntil

    fun begin(provider: String, model: String, action: String) {
        this.provider = provider
        this.model = model
        this.action = action
        detail = ""
        thinking = ""
        rounds = 0
        mcpCalls = 0
        inputTokens = 0
        outputTokens = 0
        totalTokens = 0
        visibleUntil = Long.MAX_VALUE
    }

    fun updateAction(action: String, detail: String = "") {
        this.action = action
        this.detail = detail.take(240)
    }

    fun showThinking(text: String) {
        thinking = text.trim().takeLast(220)
    }

    fun addUsage(usage: GeminiClient.Usage) {
        if (usage.empty) return
        inputTokens += usage.input
        outputTokens += usage.output
        totalTokens += usage.total
    }

    fun nextRound() {
        rounds++
    }

    fun finish() {
        visibleUntil = System.currentTimeMillis() + 3_500
        mcpActive = 0
    }

    fun startedMcp(tool: String, agent: String) {
        mcpActive++
        lastTool = tool
        action = if (agent.isBlank() || agent == "agent") "Running $tool" else "$agent · $tool"
        detail = ""
        visibleUntil = System.currentTimeMillis() + 30_000
    }

    fun finishedMcp(tool: String, ok: Boolean, ms: Long) {
        mcpCalls++
        mcpActive = (mcpActive - 1).coerceAtLeast(0)
        lastTool = tool
        action = (if (ok) "Finished " else "Failed ") + tool
        detail = "$ms ms"
        visibleUntil = System.currentTimeMillis() + 4_000
    }

    fun resetTokens() {
        inputTokens = 0
        outputTokens = 0
        totalTokens = 0
        rounds = 0
        thinking = ""
        action = ""
        detail = ""
    }

    fun tokenSummary(): String = when {
        totalTokens <= 0 -> ""
        inputTokens > 0 || outputTokens > 0 -> "${compact(inputTokens)} in · ${compact(outputTokens)} out · ${compact(totalTokens)} total"
        else -> "${compact(totalTokens)} tokens"
    }

    private fun compact(value: Long): String = when {
        value >= 1_000_000 -> String.format(java.util.Locale.US, "%.1fM", value / 1_000_000.0)
        value >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", value / 1_000.0)
        else -> value.toString()
    }
}
