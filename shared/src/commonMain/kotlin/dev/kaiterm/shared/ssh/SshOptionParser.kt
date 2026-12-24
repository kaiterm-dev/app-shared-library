package dev.kaiterm.shared.ssh

import dev.kaiterm.shared.settings.int
import dev.kaiterm.shared.settings.text
import kotlinx.serialization.json.JsonObject

/** What the built-in SSH client made of the OpenSSH-style "Additional options" lines. */
data class ParsedSshOptions(
    val options: List<SshOption> = emptyList(),
    /** Options the built-in client can't apply, shown to the user as a warning. */
    val ignored: List<String> = emptyList(),
    val ignoredConfiguration: List<String> = emptyList(),
    /** From `StrictHostKeyChecking`, when given. */
    val hostKeyChecking: HostKeyChecking? = null,
    /** From `UserKnownHostsFile`, when it names a file. */
    val knownHostsFile: String? = null
)

/** Reads `-o Name=value`, `Name=value` and a few plain flags; one parser for every app instead of one per platform. */
fun parseSshOptions(lines: List<String>): ParsedSshOptions {
    val parsed = lines.map { value -> runCatching { parseSshOptionLine(value) }.getOrElse { ParsedSshOptions(ignored = listOf(value.trim())) } }
    return ParsedSshOptions(
        options = parsed.flatMap { it.options },
        ignored = parsed.flatMap { it.ignored }.distinct(),
        ignoredConfiguration = lines.zip(parsed).filter { (_, result) -> result.ignored.isNotEmpty() }.map { (source, _) -> source.trim() },
        hostKeyChecking = parsed.lastNotNullOfOrNull { it.hostKeyChecking },
        knownHostsFile = parsed.lastNotNullOfOrNull { it.knownHostsFile }
    )
}

private fun <T, R : Any> List<T>.lastNotNullOfOrNull(transform: (T) -> R?): R? = reversed().firstNotNullOfOrNull(transform)

/**
 * The settings of an ssh or sftp connection ([prefix] is `ssh` or `sftp`) that the built-in client honours, as options
 * the native layer understands: keepalive, algorithms, address family and agent socket.
 */
fun dedicatedSshOptions(effective: JsonObject, prefix: String): List<SshOption> = buildList {
    fun text(name: String) = effective.text("${prefix}_$name").trim()
    effective.int("${prefix}_keepalive_interval", -1).takeIf { it >= 0 }?.let { add(SshOption("ServerAliveInterval", it.toString())) }
    effective.int("${prefix}_keepalive_count", -1).takeIf { it >= 1 }?.let { add(SshOption("ServerAliveCountMax", it.toString())) }
    text("ciphers").takeIf { it.isNotEmpty() }?.let { add(SshOption("CiphersCS", it)); add(SshOption("CiphersSC", it)) }
    text("macs").takeIf { it.isNotEmpty() }?.let { add(SshOption("HMACCS", it)); add(SshOption("HMACSC", it)) }
    text("kex_algorithms").takeIf { it.isNotEmpty() }?.let { add(SshOption("KeyExchange", it)) }
    text("host_key_algorithms").takeIf { it.isNotEmpty() }?.let { add(SshOption("HostKeys", it)) }
    text("address_family").takeIf { it == "ipv4" || it == "ipv6" }?.let { add(SshOption("AddressFamily", it)) }
    text("agent_socket").takeIf { it.isNotEmpty() }?.let { add(SshOption("IdentityAgent", it)) }
}

private fun parseSshOptionLine(value: String): ParsedSshOptions {
    val trimmed = value.trim()
    if (trimmed.isBlank()) return ParsedSshOptions()
    if (trimmed.startsWith("-o ") && trimmed.length > 3) return parseAssignment(trimmed.drop(3).trim().unquote())
    if (trimmed.startsWith("-o") && trimmed.length > 2 && trimmed.drop(2).contains("=")) return parseAssignment(trimmed.drop(2).trim().unquote())
    if (!trimmed.startsWith("-") && trimmed.contains("=")) return parseAssignment(trimmed.unquote())

    val tokens = splitTokens(trimmed)
    val options = mutableListOf<SshOption>()
    val ignored = mutableListOf<String>()
    var hostKeyChecking: HostKeyChecking? = null
    var knownHostsFile: String? = null
    fun add(result: ParsedSshOptions) {
        options += result.options; ignored += result.ignored
        result.hostKeyChecking?.let { hostKeyChecking = it }
        result.knownHostsFile?.let { knownHostsFile = it }
    }
    var index = 0
    while (index < tokens.size) {
        val token = tokens[index]
        when {
            token == "-o" -> { add(parseAssignment(tokens.getOrNull(index + 1) ?: error("SSH option -o needs a value."))); index += 2 }
            token.startsWith("-o") && token.length > 2 -> { add(parseAssignment(token.drop(2))); index++ }
            token == "-F" || token == "-i" -> { ignored += token; index += if (tokens.getOrNull(index + 1) != null) 2 else 1 }
            (token.startsWith("-F") || token.startsWith("-i")) && token.length > 2 -> { ignored += token; index++ }
            token == "-C" -> { options += SshOption("compression", "yes"); index++ }
            token == "-v" || token == "-vv" || token == "-vvv" -> { ignored += token; index++ }
            token.contains("=") -> { add(parseAssignment(token)); index++ }
            else -> { ignored += token; index++ }
        }
    }
    return ParsedSshOptions(options, ignored, hostKeyChecking = hostKeyChecking, knownHostsFile = knownHostsFile)
}

private fun parseAssignment(value: String): ParsedSshOptions {
    val name = value.substringBefore("=", "").trim()
    val optionValue = value.substringAfter("=", "").trim()
    if (name.isBlank() || optionValue.isBlank()) return ParsedSshOptions(ignored = listOf(value))
    val options = when (name.normalizedName()) {
        "connecttimeout" -> listOf(SshOption("timeout", optionValue))
        "compression" -> listOf(SshOption("compression", optionValue))
        "stricthostkeychecking" -> return ParsedSshOptions(hostKeyChecking = HostKeyChecking.parse(optionValue))
        "userknownhostsfile", "knownhostsfile", "globalknownhostsfile" ->
            return if (optionValue == "/dev/null") ParsedSshOptions() else ParsedSshOptions(knownHostsFile = optionValue.split(Regex("\\s+")).first())
        "ciphers" -> listOf(SshOption("ciphers-c-s", optionValue), SshOption("ciphers-s-c", optionValue))
        "ciphersctos" -> listOf(SshOption("ciphers-c-s", optionValue))
        "cipherstoc" -> listOf(SshOption("ciphers-s-c", optionValue))
        "macs" -> listOf(SshOption("hmac-c-s", optionValue), SshOption("hmac-s-c", optionValue))
        "hmacctos" -> listOf(SshOption("hmac-c-s", optionValue))
        "hmactoc" -> listOf(SshOption("hmac-s-c", optionValue))
        "kexalgorithms" -> listOf(SshOption("key-exchange", optionValue))
        "hostkeyalgorithms" -> listOf(SshOption("hostkeys", optionValue))
        "addressfamily" -> listOf(SshOption("address-family", optionValue))
        "serveraliveinterval" -> listOf(SshOption("serveraliveinterval", optionValue))
        "serveralivecountmax" -> listOf(SshOption("serveralivecountmax", optionValue))
        "identityagent" -> listOf(SshOption("identityagent", optionValue))
        else -> return ParsedSshOptions(ignored = listOf(name))
    }
    return ParsedSshOptions(options)
}

private fun splitTokens(value: String): List<String> {
    val tokens = mutableListOf<String>()
    val current = StringBuilder()
    var quote: Char? = null
    var escaping = false
    for (char in value) {
        when {
            escaping -> { current.append(char); escaping = false }
            char == '\\' -> escaping = true
            quote != null && char == quote -> quote = null
            quote != null -> current.append(char)
            char == '\'' || char == '"' -> quote = char
            char.isWhitespace() -> if (current.isNotEmpty()) { tokens += current.toString(); current.clear() }
            else -> current.append(char)
        }
    }
    if (escaping) current.append('\\')
    require(quote == null) { "SSH option \"$value\" has an unterminated quote." }
    if (current.isNotEmpty()) tokens += current.toString()
    return tokens
}

private fun String.normalizedName() = trim().filter(Char::isLetterOrDigit).lowercase()
private fun String.unquote() = trim().removeSurrounding("\"").removeSurrounding("'")
