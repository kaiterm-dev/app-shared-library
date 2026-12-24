package dev.kaiterm.shared.sync

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

object DefaultSettings {
    val document: JsonObject = buildJsonObject {
        putJsonObject("config") {
            put("font_family", "Noto Sans")
            put("font_size", 14)
            put("color_mode", "system")
            put("accent_color", "#58a6ff")
            put("theme", "KaiTerm Dark")
            put("tree_colors_enabled", true)
            put("tree_color_folder", "#ffffff")
            put("tree_color_cluster", "#ff9f6e")
            put("tree_color_ssh", "#8ff0a4")
            put("tree_color_sftp", "#f9f06b")
            put("tree_color_ftp", "#dc8add")
            put("tree_color_mysql", "#62d6e8")
            put("retain_terminal_history_on_reconnect", false)
            put("hide_commands_from_history", true)
            put("database_tls_mode", "verify")
            put("database_tls_certificate", kotlinx.serialization.json.JsonNull)
            put("database_timeout", 30)
            putJsonArray("sql_actions") {}
            put("cursor_shape", "block")
            put("on_disconnect_behavior", "wait_for_key")
            put("mobile_after_connection_actions", "ask")
            put("show_connection_type", true)
            put("show_connection_host", true)
            put("scrollback_lines", -1)
            put("scroll_on_keystroke", true)
            put("sidebar_on_right", false)
            put("scrollbar_visible", true)
            put("audible_bell", false)
            put("probe_connection_port", false)
            put("probe_connection_timeout", 5)
            put("connection_stagger", 0)
            put("ssh_force_selected_authentication", false)
            put("ssh_compression", false)
            put("ssh_unique_sock_proxy", false)
            put("ssh_timeout", 30)
            putJsonArray("ssh_additional_options") {}
            putJsonArray("ssh_actions") {}
            put("sftp_force_selected_authentication", false)
            put("sftp_compression", false)
            put("sftp_timeout", 30)
            putJsonArray("sftp_additional_options") {}
            put("ftp_active", false)
            put("ftp_passive", false)
            put("ftp_trace", false)
            put("ftp_verbose", false)
            putJsonArray("encrypted_entities") {}
            putJsonArray("ai_configurations") {}
            putJsonArray("tunnels") {}
            putJsonArray("runbooks") {}
            putJsonObject("keyboard_shortcuts") {
                put("edit_selected", "Alt+E")
                put("focus_search", "Primary+F")
                put("toggle_connection_tree", "Primary+Alt+B")
                put("split_horizontal", "Primary+Alt+H")
                put("split_vertical", "Primary+Alt+V")
                put("copy_terminal", "Primary+Shift+C")
                put("paste_terminal", "Primary+Shift+V")
                put("duplicate_terminal", "Primary+Shift+D")
                put("open_local_terminal", "Primary+Shift+T")
                put("switch_tab_previous", "Shift+ArrowLeft")
                put("switch_tab_next", "Shift+ArrowRight")
            }
        }
        put("connections", buildJsonArray {})
    }

    /** [document] with every setting it lacks filled in from the defaults, so no app invents its own fallback. */
    fun withDefaults(document: JsonObject): JsonObject {
        val defaults = this.document.getValue("config") as JsonObject
        val config = document["config"] as? JsonObject ?: JsonObject(emptyMap())
        return JsonObject(document + ("config" to JsonObject(defaults + config)))
    }

    /**
     * Settings only the desktop app has, with their defaults: window chrome, word separators, keepalive, and the
     * terminal-search shortcut. They are not part of the synced defaults, so adding them changes no sync hash.
     */
    val desktopConfig: JsonObject = buildJsonObject {
        put("window_controls_on_left", false)
        put("use_system_window_decorations", false)
        put("word_separators", "=;")
        put("ssh_keepalive_interval", 30)
        put("ssh_keepalive_count", 3)
        put("sftp_keepalive_interval", 30)
        put("sftp_keepalive_count", 3)
        putJsonObject("keyboard_shortcuts") {
            put("edit_selected", "Alt+E")
            put("focus_search", "Primary+F")
            put("toggle_connection_tree", "Primary+Alt+B")
            put("split_horizontal", "Primary+Alt+H")
            put("split_vertical", "Primary+Alt+V")
            put("search_terminal", "Primary+Shift+F")
            put("copy_terminal", "Primary+Shift+C")
            put("paste_terminal", "Primary+Shift+V")
            put("duplicate_terminal", "Primary+Shift+D")
            put("open_local_terminal", "Primary+Shift+T")
            put("switch_tab_previous", "Shift+ArrowLeft")
            put("switch_tab_next", "Shift+ArrowRight")
        }
    }
}
