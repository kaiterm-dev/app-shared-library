package dev.kaiterm.shared.ai

import dev.kaiterm.shared.settings.text
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val AI_MAX_OUTPUT_LENGTH = 30_000
const val AI_MAX_MEMORY_LENGTH = 500
const val AI_MAX_CONNECTION_MEMORIES = 25

val AI_PROVIDERS = setOf("openai", "xai", "gemini", "nvidia", "groq", "cloudflare", "ollama")

/** Providers a phone can talk to: Ollama runs on the desktop only. */
val AI_MOBILE_PROVIDERS = setOf("openai", "xai", "gemini", "nvidia", "groq", "cloudflare")

/** Runs an AI-approved command with stdin disconnected, pagers disabled, and common prompts suppressed. */
fun nonInteractiveAiCommand(command: String): String =
    "( export PAGER=cat GIT_PAGER=cat SYSTEMD_PAGER=cat MANPAGER=cat BAT_PAGER=cat GIT_TERMINAL_PROMPT=0 SSH_ASKPASS_REQUIRE=never CI=1 DEBIAN_FRONTEND=noninteractive; " +
        "function less { cat \"\$@\"; }; function more { cat \"\$@\"; }; $command ) </dev/null"

/** Removes keys, tokens and passwords from terminal text before it is sent to a model, and keeps only the most recent output. */
fun redactSensitiveAiText(value: String): String {
    var text = value
    text = Regex("-----BEGIN [^-]*PRIVATE KEY-----[\\s\\S]*?-----END [^-]*PRIVATE KEY-----", RegexOption.IGNORE_CASE)
        .replace(text, "[REDACTED PRIVATE KEY]")
    text = Regex("\\bBearer\\s+[A-Za-z0-9._~+/-]+=*", RegexOption.IGNORE_CASE).replace(text, "Bearer [REDACTED]")
    text = Regex("\\bsk-[A-Za-z0-9_-]{12,}\\b").replace(text, "[REDACTED API KEY]")
    text = Regex("\\bAIza[A-Za-z0-9_-]{20,}\\b").replace(text, "[REDACTED API KEY]")
    text = Regex("\\b(Authorization\\s*[:=]\\s*Basic)\\s+[A-Za-z0-9+/]+=*", RegexOption.IGNORE_CASE).replace(text) { "${it.groupValues[1]} [REDACTED]" }
    text = Regex("://([^/\\s:@]+):[^@\\s/]+@").replace(text) { "://${it.groupValues[1]}:[REDACTED]@" }
    // The keyword may sit inside a longer name (DB_PASSWORD, secretKey) or be quoted, as in JSON.
    text = Regex("((?:password|passwd|token|secret|api[_-]?key)[\\w.-]*[\"']?)\\s*[:=]\\s*(\"[^\"]*\"|'[^']*'|[^\\s,;]+)", RegexOption.IGNORE_CASE)
        .replace(text) { "${it.groupValues[1]}=[REDACTED]" }
    if (text.length > AI_MAX_OUTPUT_LENGTH) text = "[Earlier output omitted]\n" + text.takeLast(AI_MAX_OUTPUT_LENGTH)
    return text
}

fun normalizeAiMemoryText(value: String): String =
    redactSensitiveAiText(value.replace(Regex("\\s+"), " ").trim()).take(AI_MAX_MEMORY_LENGTH).trim()

/** A connection's saved AI memories: redacted, de-duplicated, and capped at the most recent [AI_MAX_CONNECTION_MEMORIES]. */
fun normalizeConnectionAiMemories(value: JsonArray?): JsonArray {
    val seen = mutableSetOf<String>()
    val memories = mutableListOf<JsonObject>()
    (value ?: JsonArray(emptyList())).forEach { element ->
        val item = element as? JsonObject ?: return@forEach
        val text = normalizeAiMemoryText(item.text("text"))
        val key = text.lowercase()
        if (text.isBlank() || key in seen) return@forEach
        seen += key
        memories += buildJsonObject {
            put("uuid", item.text("uuid"))
            put("text", text)
            put("source", item.text("source", "user_approved").ifBlank { "user_approved" })
            put("confidence", item.text("confidence", "observed").ifBlank { "observed" })
            put("created_at", item.text("created_at"))
            put("updated_at", item.text("updated_at"))
            put("last_verified_at", item.text("last_verified_at"))
        }
    }
    return JsonArray(memories.takeLast(AI_MAX_CONNECTION_MEMORIES))
}

/** Save-time check of the AI configuration list; [providers] are the ones this app can use. */
fun validateAiConfigurations(configurations: List<JsonObject>, providers: Set<String> = AI_PROVIDERS): String? {
    val names = mutableSetOf<String>()
    configurations.forEach { configuration ->
        val name = configuration.text("name").trim()
        val provider = configuration.text("provider").ifBlank { "openai" }
        if (name.isEmpty()) return "Every AI configuration needs a name."
        if (!names.add(name.lowercase())) return "AI configuration names must be unique."
        if (provider !in providers) return "\"$name\" uses ${provider.replaceFirstChar { it.uppercase() }}, which isn't available on this device."
        if (configuration.text("model").trim().isEmpty()) return "Choose a model for \"$name\"."
        if (provider == "cloudflare" && configuration.text("account_id").trim().isEmpty()) return "Enter the Cloudflare account ID for \"$name\"."
    }
    return null
}
