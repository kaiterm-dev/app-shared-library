package dev.kaiterm.shared.sync

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncRulesTest {
    @Test
    fun criticalDataRequiresSecretsOrActions() {
        assertFalse(hasCriticalSyncData(buildJsonObject { put("config", JsonObject(emptyMap())) }))
        assertTrue(hasCriticalSyncData(buildJsonObject {
            put("config", buildJsonObject { put("ssh_actions", buildJsonArray { add(JsonObject(emptyMap())) }) })
        }))
    }

    @Test
    fun localSettingsAndConnectionStateAreNotSynced() {
        val document = buildJsonObject {
            put("config", buildJsonObject { put("shell_program", "zsh"); put("font_size", 14) })
            put("connections", buildJsonArray {
                add(buildJsonObject { put("uuid", "connection"); put("ack_ssh_options_warning_checksum", "warning"); put("mobile_startup_actions_checksum", "startup") })
            })
        }
        val stripped = stripLocalOnlyConfig(document)
        assertEquals(setOf("font_size"), (stripped["config"] as JsonObject).keys)
        assertEquals(setOf("uuid"), ((stripped["connections"] as JsonArray).single() as JsonObject).keys)
    }

    @Test
    fun epochTimesAreFormattedAsIsoInstants() {
        assertEquals("1970-01-01T00:00:00.000Z", isoInstant(0))
        assertEquals("2023-11-14T22:13:20.000Z", isoInstant(1_700_000_000_000))
        assertEquals("1969-12-31T23:59:59.999Z", isoInstant(-1))
    }
}
