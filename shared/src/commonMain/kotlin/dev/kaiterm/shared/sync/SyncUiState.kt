package dev.kaiterm.shared.sync

data class SyncUiState(
    val signedIn: Boolean = false,
    val email: String = "",
    val userLabel: String = "",
    val hasPasskey: Boolean = false,
    val recoveryCodeCount: Int = 0,
    val verificationSent: Boolean = false,
    val busy: Boolean = false,
    val message: String = "",
    val isError: Boolean = false,
    val passkeyUrl: String? = null,
    val revision: Int? = null,
    val updatedAt: String? = null,
    val connectionCount: Int = 0,
    val configFieldCount: Int = 0,
    val unknownConfigFields: Int = 0,
    val hasRetainedDocument: Boolean = false,
    val hasStoredPassphrase: Boolean = false
)
