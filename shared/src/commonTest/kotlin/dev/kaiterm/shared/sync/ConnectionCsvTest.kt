package dev.kaiterm.shared.sync

import dev.kaiterm.shared.connection.ConnectionResolver
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFailsWith

class ConnectionCsvTest {
    @Test
    fun preservesDatabaseSettingsAndRemapsSshAndCertificateReferences() {
        val certificate = "-----BEGIN CERTIFICATE-----\nexample\n-----END CERTIFICATE-----"
        val document = buildJsonObject {
            put("config", buildJsonObject {
                put("database_tls_mode", "verify"); put("database_tls_certificate", "ca"); put("database_timeout", 42)
                put("probe_connection_port", true); put("probe_connection_timeout", 9)
                put("encrypted_entities", buildJsonArray {
                    add(buildJsonObject { put("uuid", "ca"); put("type", "tls_certificate"); put("public_key", certificate) })
                })
            })
            put("connections", buildJsonArray {
                add(buildJsonObject { put("uuid", "db"); put("name", "Database"); put("type", "mysql"); put("host", "db"); put("port", 3306); put("auth_user", "alice"); put("auth_password", "secret"); put("database_name", "app"); put("database_route", "ssh"); put("database_ssh_profile", "jump") })
                add(buildJsonObject { put("uuid", "jump"); put("name", "Jump"); put("type", "ssh"); put("host", "jump"); put("port", 22); put("auth_user", "bob"); put("auth_password", "jump-secret") })
            })
        }
        var next = 0
        val imported = ConnectionCsvImporter.parse(ConnectionCsvExporter.export(document)) { "new-${next++}" }
        val database = imported.connections.first()
        assertEquals("app", database["database_name"]!!.jsonPrimitive.content)
        assertEquals("ssh", database["database_route"]!!.jsonPrimitive.content)
        assertEquals(imported.connections.last()["uuid"], database["database_ssh_profile"])
        assertEquals("42", database["database_timeout"]!!.jsonPrimitive.content)
        assertEquals("true", database["probe_connection_port"]!!.jsonPrimitive.content)
        assertEquals("9", database["probe_connection_timeout"]!!.jsonPrimitive.content)
        val restored = buildJsonObject {
            put("config", buildJsonObject { put("encrypted_entities", JsonArray(imported.secrets)) })
            put("connections", JsonArray(imported.connections))
        }
        val resolved = assertNotNull(ConnectionResolver(restored).resolve(database).databaseParams)
        assertEquals("app", resolved.database)
        assertEquals("verify", resolved.tlsMode)
        assertEquals(certificate, resolved.certificate)
        assertEquals("jump", assertNotNull(resolved.ssh).host)
    }

    @Test
    fun exportsNumbersStoredAsDoublesAsWholeNumbers() {
        val document = buildJsonObject {
            put("config", buildJsonObject { put("database_timeout", 30.0); put("probe_connection_timeout", 5.0) })
            put("connections", buildJsonArray {
                add(buildJsonObject { put("uuid", "db"); put("name", "Database"); put("type", "mysql"); put("host", "db"); put("port", 3306.0); put("auth_user", "alice"); put("auth_password", "secret"); put("database_name", "app") })
            })
        }
        val database = ConnectionCsvImporter.parse(ConnectionCsvExporter.export(document)) { "new" }.connections.single()
        assertEquals("3306", database["port"]!!.jsonPrimitive.content)
        assertEquals("30", database["database_timeout"]!!.jsonPrimitive.content)
        assertEquals("5", database["probe_connection_timeout"]!!.jsonPrimitive.content)
    }

    @Test
    fun rejectsMissingDatabaseSshProfile() {
        val csv = "name,type,ip,port,folder,username,password,key_file,key_passphrase,database_route,database_ssh_profile\n" +
            "db,mysql,host,3306,,alice,secret,,,ssh,missing\n"
        assertFailsWith<IllegalStateException> { ConnectionCsvImporter.parse(csv) { "id" } }
        val document = buildJsonObject {
            put("config", JsonObject(emptyMap()))
            put("connections", buildJsonArray {
                add(buildJsonObject { put("name", "db"); put("type", "mysql"); put("host", "host"); put("database_route", "ssh"); put("database_ssh_profile", "missing") })
            })
        }
        assertFailsWith<IllegalArgumentException> { ConnectionCsvExporter.export(document) }
    }

    @Test
    fun exportsAndImportsEveryConnectionType() {
        val document = buildJsonObject {
            put("config", buildJsonObject {
                put("encrypted_entities", buildJsonArray {
                    add(buildJsonObject { put("uuid", "password"); put("type", "password"); put("user", ""); put("password", "secret") })
                })
            })
            put("connections", buildJsonArray {
                listOf("ssh", "sftp", "ftp", "mysql").forEachIndexed { index, type ->
                    add(buildJsonObject {
                        put("name", type); put("type", type); put("host", "host-$index"); put("port", 1000 + index)
                        put("folder", "servers"); put("identity_uuid", "password"); put("auth_user", "user-$index")
                    })
                }
            })
        }
        var next = 0
        val result = ConnectionCsvImporter.parse(ConnectionCsvExporter.export(document)) { "id-${next++}" }
        assertEquals(listOf("ssh", "sftp", "ftp", "mysql"), result.connections.map { it["type"]!!.jsonPrimitive.content })
        assertEquals(listOf("1000", "1001", "1002", "1003"), result.connections.map { it["port"]!!.jsonPrimitive.content })
        assertEquals(listOf("user-0", "user-1", "user-2", "user-3"), result.secrets.map { it["user"]!!.jsonPrimitive.content })
        assertEquals(0, result.skippedRows)
        val imported = buildJsonObject {
            put("config", buildJsonObject { put("encrypted_entities", JsonArray(result.secrets)) })
            put("connections", JsonArray(result.connections))
        }
        val database = assertNotNull(ConnectionResolver(imported).resolve(result.connections.last()).databaseParams)
        assertEquals("user-3", database.username)
        assertEquals("secret", database.password)
    }

    @Test
    fun importsDefaultPortsAndExportsLegacySshType() {
        val csv = "name,type,ip,port,folder,username,password,key_file,key_passphrase\n" +
            "shell,ssh,host,,,,,,\nfiles,sftp,host,,,,,,\nftp,ftp,host,,,,,,\ndb,mysql,host,,,,,,\n"
        var next = 0
        val result = ConnectionCsvImporter.parse(csv) { "id-${next++}" }
        assertEquals(listOf("22", "22", "21", "3306"), result.connections.map { it["port"]!!.jsonPrimitive.content })
        val legacy = buildJsonObject {
            put("config", JsonObject(emptyMap()))
            put("connections", buildJsonArray { add(buildJsonObject { put("name", "legacy"); put("host", "host") }) })
        }
        assertEquals("ssh", ConnectionCsvImporter.parse(ConnectionCsvExporter.export(legacy)) { "id" }.connections.single()["type"]!!.jsonPrimitive.content)
    }
}
