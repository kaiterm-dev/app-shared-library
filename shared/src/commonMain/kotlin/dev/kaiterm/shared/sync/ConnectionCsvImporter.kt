package dev.kaiterm.shared.sync

import dev.kaiterm.shared.settings.bool
import dev.kaiterm.shared.settings.int
import dev.kaiterm.shared.settings.text
import dev.kaiterm.shared.settings.wholeNumber
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

const val CONNECTIONS_CSV_TEMPLATE = "name,type,ip,port,folder,username,password,key_file,key_passphrase,connection_id,database_name,database_route,database_ssh_profile,database_tls_mode,database_tls_certificate,database_timeout,probe_connection_port,probe_connection_timeout\nexample ssh,ssh,192.0.2.10,22,examples,alice,change-me,,,ssh-example,,,,,,,,\nexample database,mysql,192.0.2.12,3306,examples,carol,change-me,,,database-example,app,ssh,ssh-example,verify,,30,false,5\n"

data class CsvImportResult(
    val connections: List<JsonObject>,
    val secrets: List<JsonObject>,
    val skippedRows: Int,
    val skippedReasons: List<String>
)

object ConnectionCsvImporter {
    private val requiredHeaders = listOf("name", "type", "ip", "port", "folder", "username", "password", "key_file", "key_passphrase")

    fun parse(text: String, newUuid: () -> String): CsvImportResult {
        val rows = parseRows(text)
        require(rows.isNotEmpty()) { "CSV file is empty." }
        val headers = rows.first().map { it.removePrefix("\uFEFF").trim().lowercase() }
        val missing = requiredHeaders.filterNot(headers::contains)
        require(missing.isEmpty()) { "CSV is missing required column${if (missing.size == 1) "" else "s"}: ${missing.joinToString()}" }
        val connections = mutableListOf<JsonObject>()
        val secrets = mutableListOf<JsonObject>()
        val credentialIds = mutableMapOf<List<String>, String>()
        val skipped = mutableListOf<String>()
        val importedIds = mutableMapOf<String, String>()
        val databaseRoutes = mutableMapOf<String, String>()
        rows.drop(1).forEachIndexed { index, row ->
            val rowNumber = index + 2
            if (row.all(String::isBlank)) return@forEachIndexed
            if (row.size != headers.size) {
                skipped += "row $rowNumber: expected ${headers.size} column${if (headers.size == 1) "" else "s"}, found ${row.size}"
                return@forEachIndexed
            }
            val record = headers.zip(row).toMap()
            val name = record["name"].orEmpty().trim()
            val host = record["ip"].orEmpty().trim()
            if (name.isEmpty() || host.isEmpty()) {
                skipped += "row $rowNumber: missing name or ip"
                return@forEachIndexed
            }
            require(record["key_file"].orEmpty().isBlank() || record["key_file"].orEmpty().trim().startsWith("-----BEGIN ")) {
                "CSV row $rowNumber references a key file. Android cannot read sibling files selected through the document picker; import that row on desktop or leave key_file empty."
            }
            val importedType = record["type"].orEmpty().trim().lowercase()
            val type = importedType.takeIf { it in setOf("ssh", "sftp", "ftp", "mysql") } ?: "ssh"
            val portText = record["port"].orEmpty().trim()
            val port = if (portText.isEmpty()) when (type) { "ftp" -> 21; "mysql" -> 3306; else -> 22 } else portText.toIntOrNull()
            if (port == null || port !in 1..65535) {
                skipped += "row $rowNumber: invalid port \"$portText\""
                return@forEachIndexed
            }
            val user = record["username"].orEmpty().trim()
            val password = record["password"].orEmpty()
            val privateKey = record["key_file"].orEmpty().takeIf { it.trim().startsWith("-----BEGIN ") }.orEmpty()
            val keyPassphrase = record["key_passphrase"].orEmpty()
            val identity = if (user.isEmpty() && password.isEmpty() && privateKey.isEmpty()) null else {
                val credential = listOf(user, password, privateKey, keyPassphrase)
                credentialIds.getOrPut(credential) {
                    newUuid().also { uuid ->
                        val prefix = if (privateKey.isEmpty()) "Imported login" else "Imported key"
                        val label = if (user.isNotEmpty()) "$prefix $user" else "$prefix ${secrets.size + 1}"
                        secrets += buildJsonObject {
                            put("uuid", uuid); put("type", if (privateKey.isEmpty()) "login_password" else "login_key"); put("label", label)
                            put("slug", slug(label)); put("user", user); put("password", if (password.isEmpty() || privateKey.isNotEmpty()) JsonNull else JsonPrimitive(password))
                            put("key_passphrase", if (keyPassphrase.isEmpty() || privateKey.isEmpty()) JsonNull else JsonPrimitive(keyPassphrase)); put("private_key", if (privateKey.isEmpty()) JsonNull else JsonPrimitive(privateKey)); put("public_key", "")
                        }
                    }
                }
            }
            val uuid = newUuid()
            val sourceId = record["connection_id"].orEmpty().trim()
            if (sourceId.isNotEmpty()) require(importedIds.put(sourceId, uuid) == null) { "CSV connection_id \"$sourceId\" is duplicated." }
            var connection = defaultConnection(uuid, name, type, host, port, record["folder"].orEmpty().trim(), identity)
            if (type == "mysql") {
                val route = record["database_route"].orEmpty().trim().lowercase().ifEmpty { "direct" }
                require(route in setOf("direct", "ssh")) { "CSV row $rowNumber has an invalid database route." }
                val routeId = record["database_ssh_profile"].orEmpty().trim()
                if (route == "ssh") {
                    require(routeId.isNotEmpty()) { "CSV row $rowNumber needs a database SSH profile connection_id." }
                    databaseRoutes[uuid] = routeId
                }
                val fields = mutableMapOf<String, JsonElement>(
                    "database_name" to JsonPrimitive(record["database_name"].orEmpty()),
                    "database_route" to JsonPrimitive(route)
                )
                val tlsMode = record["database_tls_mode"].orEmpty().trim().lowercase()
                val certificate = record["database_tls_certificate"].orEmpty().trim()
                val timeout = record["database_timeout"].orEmpty().trim()
                val probe = record["probe_connection_port"].orEmpty().trim().lowercase()
                val probeTimeout = record["probe_connection_timeout"].orEmpty().trim()
                if (listOf(tlsMode, certificate, timeout, probe, probeTimeout).any(String::isNotEmpty)) {
                    require(tlsMode.isEmpty() || tlsMode in setOf("disabled", "trust", "verify")) { "CSV row $rowNumber has an invalid database TLS mode." }
                    require(timeout.isEmpty() || timeout.toIntOrNull()?.let { it in 1..3600 } == true) { "CSV row $rowNumber has an invalid database timeout." }
                    require(probe.isEmpty() || probe in setOf("true", "false")) { "CSV row $rowNumber has an invalid probe setting." }
                    require(probeTimeout.isEmpty() || probeTimeout.toIntOrNull()?.let { it >= 0 } == true) { "CSV row $rowNumber has an invalid probe timeout." }
                    fields["override_globals"] = JsonPrimitive(true)
                    if (tlsMode.isNotEmpty()) fields["database_tls_mode"] = JsonPrimitive(tlsMode)
                    if (timeout.isNotEmpty()) fields["database_timeout"] = JsonPrimitive(timeout.toInt())
                    if (probe.isNotEmpty()) fields["probe_connection_port"] = JsonPrimitive(probe == "true")
                    if (probeTimeout.isNotEmpty()) fields["probe_connection_timeout"] = JsonPrimitive(probeTimeout.toInt())
                    if (certificate.isNotEmpty()) {
                        require(certificate.startsWith("-----BEGIN CERTIFICATE-----") && certificate.endsWith("-----END CERTIFICATE-----")) { "CSV row $rowNumber needs a PEM CA certificate." }
                        val certificateId = newUuid()
                        secrets += buildJsonObject {
                            put("uuid", certificateId); put("type", "tls_certificate"); put("label", "Imported CA $name")
                            put("slug", "imported-ca-${slug(certificateId)}"); put("public_key", certificate)
                        }
                        fields["database_tls_certificate"] = JsonPrimitive(certificateId)
                    }
                }
                connection = JsonObject(connection + fields)
            }
            connections += connection
        }
        require(connections.isNotEmpty()) { "CSV did not contain any importable connection rows." }
        databaseRoutes.forEach { (uuid, sourceId) ->
            val targetId = importedIds[sourceId] ?: error("CSV database SSH profile \"$sourceId\" was not imported.")
            require(connections.any { it.text("uuid") == targetId && it.text("type") == "ssh" }) { "CSV database SSH profile \"$sourceId\" is not an SSH connection." }
            val index = connections.indexOfFirst { it.text("uuid") == uuid }
            connections[index] = JsonObject(connections[index] + ("database_ssh_profile" to JsonPrimitive(targetId)))
        }
        return CsvImportResult(connections, secrets, skipped.size, skipped)
    }

    private fun defaultConnection(uuid: String, name: String, type: String, host: String, port: Int, folder: String, identity: String?) = buildJsonObject {
        put("uuid", uuid); put("name", name); put("type", type); put("folder", folder); put("host", host); put("port", port)
        put("identity_uuid", identity?.let(::JsonPrimitive) ?: JsonNull); put("auth_user", ""); put("auth_password", JsonNull); put("auth_private_key", JsonNull); put("auth_key_passphrase", JsonNull)
        put("probe_connection_port", false); put("probe_connection_timeout", 0); put("override_globals", false)
        listOf("ssh_compression", "ssh_unique_sock_proxy", "ssh_force_selected_authentication", "sftp_compression", "sftp_force_selected_authentication", "ftp_active", "ftp_passive", "ftp_trace", "ftp_verbose").forEach { put(it, false) }
        put("ssh_timeout", 0); put("sftp_timeout", 0)
        put("ssh_persistence", "none")
        listOf("ssh_additional_options", "ssh_before_connection", "ssh_after_connection", "ssh_actions", "sftp_additional_options", "sftp_before_connection", "ftp_before_connection").forEach { put(it, buildJsonArray {}) }
        put("ssh_proxy_jump", JsonNull); put("sftp_proxy_jump", JsonNull)
    }

    private fun parseRows(text: String): List<List<String>> {
        val rows = mutableListOf<List<String>>(); var row = mutableListOf<String>(); val value = StringBuilder(); var quoted = false; var index = 0
        while (index < text.length) {
            val char = text[index]
            when {
                quoted && char == '"' && text.getOrNull(index + 1) == '"' -> { value.append('"'); index++ }
                char == '"' -> quoted = !quoted
                !quoted && char == ',' -> { row += value.toString(); value.clear() }
                !quoted && char == '\n' -> { row += value.toString(); value.clear(); rows += row; row = mutableListOf() }
                char != '\r' -> value.append(char)
            }
            index++
        }
        require(!quoted) { "CSV contains an unterminated quoted value." }
        if (value.isNotEmpty() || row.isNotEmpty()) { row += value.toString(); rows += row }
        return rows
    }

    private fun slug(value: String) = value.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "secret" }
}

object ConnectionCsvExporter {
    fun export(document: JsonObject): String {
        val config = document["config"]?.jsonObject ?: JsonObject(emptyMap())
        val identities = (config["encrypted_entities"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.associateBy { it["uuid"]?.jsonPrimitive?.content.orEmpty() }
        val rows = mutableListOf(CONNECTIONS_CSV_TEMPLATE.substringBefore('\n'))
        val connections = (document["connections"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
        connections.forEach { connection ->
            val identity = identities[connection["identity_uuid"]?.jsonPrimitive?.contentOrNull.orEmpty()]
            val user = identity?.get("user")?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { connection["auth_user"]?.jsonPrimitive?.contentOrNull.orEmpty() }
            val privateKey = secret(identity?.get("private_key") ?: connection["auth_private_key"])
            val mysql = connection.text("type") == "mysql"
            if (mysql && connection.text("database_route") == "ssh") {
                val profile = connection.text("database_ssh_profile")
                require(profile.isNotBlank() && connections.any { it.text("uuid") == profile && it.text("type").ifBlank { "ssh" } == "ssh" }) {
                    "The database SSH profile was not found for CSV export."
                }
            }
            val effective = if (connection.bool("override_globals")) connection else config
            val certificateId = if (mysql) effective.text("database_tls_certificate") else ""
            val certificate = if (certificateId.isEmpty()) "" else {
                val saved = identities[certificateId] ?: error("The selected TLS certificate was not found for CSV export.")
                require(saved.text("type") == "tls_certificate" && saved.text("public_key").isNotBlank()) { "The selected TLS certificate is invalid for CSV export." }
                saved.text("public_key")
            }
            val values = listOf(
                connection["name"]?.jsonPrimitive?.contentOrNull, connection["type"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "ssh" },
                connection["host"]?.jsonPrimitive?.contentOrNull, connection["port"].wholeNumber()?.toString(),
                connection["folder"]?.jsonPrimitive?.contentOrNull, user,
                if (privateKey.isEmpty()) secret(identity?.get("password") ?: connection["auth_password"]) else "",
                privateKey, if (privateKey.isEmpty()) "" else secret(identity?.get("key_passphrase") ?: connection["auth_key_passphrase"]),
                connection.text("uuid"), if (mysql) connection.text("database_name") else "", if (mysql) connection.text("database_route").ifBlank { "direct" } else "",
                if (mysql) connection.text("database_ssh_profile") else "", if (mysql) effective.text("database_tls_mode").ifBlank { "verify" } else "",
                certificate, if (mysql) effective.int("database_timeout", 30).toString() else "",
                if (mysql) effective.bool("probe_connection_port").toString() else "", if (mysql) effective.int("probe_connection_timeout", 5).toString() else ""
            )
            rows += values.joinToString(",") { csv(it.orEmpty()) }
        }
        return rows.joinToString("\n", postfix = "\n")
    }

    private fun secret(value: kotlinx.serialization.json.JsonElement?): String = (value as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun csv(value: String): String = if (value.any { it == ',' || it == '"' || it == '\r' || it == '\n' }) "\"${value.replace("\"", "\"\"")}\"" else value
}
