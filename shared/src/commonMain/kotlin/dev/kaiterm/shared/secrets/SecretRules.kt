package dev.kaiterm.shared.secrets

import dev.kaiterm.shared.settings.text
import kotlinx.serialization.json.JsonObject

private val pemCertificateRegex = Regex("""^\s*-----BEGIN CERTIFICATE-----[\s\S]+-----END CERTIFICATE-----\s*$""")

fun slugifySecret(value: String): String =
    value.trim().lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "secret" }

/** [base] made unique among [used] by appending -2, -3... */
fun uniqueSecretSlug(base: String, used: Set<String>): String {
    var slug = base
    var suffix = 2
    while (slug in used) slug = "$base-${suffix++}"
    return slug
}

/** A new secret row nobody has filled in yet. */
fun isBlankSecret(secret: JsonObject): Boolean =
    listOf("label", "user", "password", "key_passphrase", "private_key", "public_key", "agent_fingerprint").all { secret.text(it).isBlank() }

/** Row-by-row checks so a malformed secret can't be saved silently; returns the message to show, or null. */
fun validateSecrets(secrets: List<JsonObject>): String? {
    val seenSlugs = mutableSetOf<String>()
    secrets.forEachIndexed { index, secret ->
        if (isBlankSecret(secret)) return@forEachIndexed
        val label = secret.text("label")
        val slug = secret.text("slug")
        val type = secret.text("type").ifBlank { "password" }
        val name = label.ifBlank { "Secret #${index + 1}" }
        if (label.isBlank()) return "\"$name\" needs a label."
        if (slug.isBlank()) return "\"$name\" needs a slug."
        if (!seenSlugs.add(slug)) return "Secret slugs need to be unique: \"$slug\" is used more than once."
        // Secrets saved on a phone keep their values encrypted in objects, so only plain-text emptiness is checked here.
        val password = secret["password"]
        val hasPassword = password != null && password !is kotlinx.serialization.json.JsonNull && (password !is kotlinx.serialization.json.JsonPrimitive || password.content.isNotBlank())
        val privateKey = secret["private_key"]
        val hasPrivateKey = privateKey != null && privateKey !is kotlinx.serialization.json.JsonNull && (privateKey !is kotlinx.serialization.json.JsonPrimitive || privateKey.content.isNotBlank())
        if ((type == "password" || type == "login_password") && !hasPassword) return "\"$name\" needs a password."
        if (type == "login_password" && secret.text("user").isBlank()) return "\"$name\" needs a username."
        if (type == "login_key" && !hasPrivateKey && secret.text("public_key").isBlank()) return "\"$name\" needs key material."
        if (type == "tls_certificate" && !pemCertificateRegex.matches(secret.text("public_key"))) return "\"$name\" needs a PEM certificate."
        if (type == "ssh_agent" && secret.text("user").isBlank() && secret.text("public_key").isBlank() && secret.text("agent_fingerprint").isBlank())
            return "\"$name\" needs a username, public key, or fingerprint."
    }
    return null
}

/** Finds the secret behind a `{password slug}`-style placeholder; a missing or duplicated slug is an error, never an empty value. */
fun findSecretBySlug(secrets: List<JsonObject>, slug: String): JsonObject {
    val matches = secrets.filter { it.text("slug").trim() == slug.trim() }
    require(matches.isNotEmpty()) { "Secret slug \"$slug\" was not found." }
    require(matches.size == 1) { "Secret slug \"$slug\" is ambiguous." }
    return matches.single()
}
