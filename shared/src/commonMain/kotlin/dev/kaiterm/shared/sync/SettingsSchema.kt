package dev.kaiterm.shared.sync

/** Desktop field names are tracked here for compatibility audits. Unknown JSON fields are still retained. */
object SettingsSchema {
    val configFields = setOf(
        "font_family", "font_size", "color_mode", "accent_color", "theme",
        "tree_colors_enabled", "tree_color_folder", "tree_color_cluster", "tree_color_ssh", "tree_color_sftp", "tree_color_ftp", "tree_color_mysql", "retain_terminal_history_on_reconnect", "hide_commands_from_history",
        "cursor_shape", "on_disconnect_behavior", "mobile_after_connection_actions", "show_connection_type", "show_connection_host", "scrollback_lines", "scroll_on_keystroke",
        "sidebar_on_right", "scrollbar_visible", "audible_bell", "probe_connection_port",
        "probe_connection_timeout", "connection_stagger", "encrypted_entities",
        "ssh_force_selected_authentication", "ssh_compression",
        "ssh_unique_sock_proxy", "ssh_timeout", "ssh_additional_options", "ssh_actions", "sql_actions", "database_tls_mode", "database_tls_certificate", "database_timeout",
        "sftp_force_selected_authentication", "sftp_compression", "sftp_timeout", "sftp_additional_options",
        "ftp_active", "ftp_passive", "ftp_trace", "ftp_verbose", "ftp_tls", "ssh_host_key_checking", "sftp_host_key_checking", "ftp_host_key_checking", "ssh_keepalive_interval", "ssh_keepalive_count", "ssh_ciphers", "ssh_macs", "ssh_kex_algorithms", "ssh_host_key_algorithms", "ssh_address_family", "ssh_agent_socket", "ssh_known_hosts_file", "sftp_keepalive_interval", "sftp_keepalive_count", "sftp_ciphers", "sftp_macs", "sftp_kex_algorithms", "sftp_host_key_algorithms", "sftp_address_family", "sftp_agent_socket", "sftp_known_hosts_file", "word_separators", "window_controls_on_left", "use_system_window_decorations", "tunnels", "runbooks",
        "ai_configurations", "shell_program",
        "keyboard_shortcuts"
    )

    val connectionFields = setOf(
        "database_name", "database_route", "database_ssh_profile",
        "name", "type", "folder", "ai_context", "identity_uuid", "auth_user", "auth_password",
        "auth_private_key", "auth_key_passphrase", "host", "port", "uuid", "ssh_proxy_jump",
        "sftp_proxy_jump", "override_globals", "ssh_force_selected_authentication", "sftp_force_selected_authentication", "probe_connection_port", "probe_connection_timeout",
        "ssh_compression", "ssh_persistence",
        "ssh_unique_sock_proxy", "ssh_timeout",
        "ssh_additional_options", "ssh_before_connection", "ssh_after_connection", "ssh_actions", "sql_actions", "database_tls_mode", "database_tls_certificate", "database_timeout",
        "sftp_compression", "sftp_timeout", "sftp_additional_options",
        "sftp_before_connection", "ftp_active", "ftp_passive", "ftp_trace", "ftp_verbose", "ftp_tls", "ssh_host_key_checking", "sftp_host_key_checking", "ftp_host_key_checking", "ssh_keepalive_interval", "ssh_keepalive_count", "ssh_ciphers", "ssh_macs", "ssh_kex_algorithms", "ssh_host_key_algorithms", "ssh_address_family", "ssh_agent_socket", "ssh_known_hosts_file", "sftp_keepalive_interval", "sftp_keepalive_count", "sftp_ciphers", "sftp_macs", "sftp_kex_algorithms", "sftp_host_key_algorithms", "sftp_address_family", "sftp_agent_socket", "sftp_known_hosts_file",
        "ftp_before_connection", "ai_memories"
    )

    val clusterFields = setOf("name", "open_mode", "connection_uuids", "folder_paths", "uuid")
    val localOnlyConfigFields = setOf(
        "shell_program"
    )
}
