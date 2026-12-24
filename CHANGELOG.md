# Changelog

## Unreleased

- **2026-12-22**:
  - Close an SSH connection that finishes connecting after its tab, tunnel or file browser was already closed.
  - Record a downloaded cloud revision only after the settings are stored on the device, so a failed save can no longer lead to older settings replacing newer ones in the cloud.
  - Ask for the code shown in the browser to finish a passkey sign-in, so a passkey link sent to someone else cannot be used to sign in as them.
  - Update OpenSSL to 3.5.10 for Android and macOS, and Activity Compose to 1.13.1.
  - Try the next address of a host when a connection attempt times out, and stop a rare crash when a remote tunnel closes.
  - Connect FTP passive transfers to the server itself, and keep the FTP session usable after a failed transfer.
  - In the database console, accept a statement terminator typed inside a quote or comment as text, show control characters in results as escapes, and keep long results from ending the session.
  - Hide credentials inside URLs, Basic authorization headers and prefixed variable names from AI providers.
  - Export whole numbers for ports and timeouts in the connections CSV.
  - Leave secret placeholders that appear inside a variable's value unexpanded.

- **2026-12-10**:
  - Stop a multi-step action when one of its middle steps fails, and wait for its last command before reporting it finished.

- **2026-12-04**:
  - Preserve MySQL connection types, database settings, SSH routes and usernames when exporting and importing connections as CSV.

- **2026-11-24**:
  - Show the action name for visible hidden actions instead of a blank line, without revealing their commands.

- **2026-11-02**:
  - Run every result from semicolon-separated MySQL and MariaDB statements in the iOS database terminal, including `\\G;` vertical output.

- **2026-10-30**:
  - Verify downloaded OpenSSL and libssh2 source archives before building desktop SSH libraries.
  - Keep a hidden terminal status probe from adding an extra shell prompt.

- **2026-10-29**:
  - Keep the shared database terminal buffers bounded and close a stalled session instead of accumulating unbounded output.

- **2026-10-28**:
  - Keep remote post-connection action output visible while hiding KaiTerm's command wrapper and status marker.
  - Keep AI command wrappers out of terminal output while leaving the approved command and its output visible.

- **2026-10-25**:
  - Avoid cloud sync conflicts caused by settings defaults added after the last sync.
  - Show original action commands instead of their history and status wrappers.

- **2026-10-20**:
  - Remove SSH and SFTP options that the built-in clients do not support, including agent forwarding, forced PTY, and verbosity controls.
  - Make shared settings, runbooks, tunnels, host failover, and encrypted sync available without plan limits.
  - Show a clear empty-cloud message instead of a JSON parsing error when there is nothing to download.
  - Use correct singular and plural wording in counts and messages.

- **2026-10-10**:
  - Show the Run card when an AI model writes its proposed command as JSON text instead of a tool call, as some Cloudflare Workers AI models do.
  - Add NVIDIA (Nemotron and other NVIDIA-hosted models) and Groq as AI providers.
  - Add Cloudflare Workers AI as an AI provider; it needs your Cloudflare account ID alongside the API token.

- **2026-10-08**:
  - Skip the connection port probe when a connection has a single host.
  - Fix intermittent "Unable to exchange encryption keys" errors on servers using socket-activated sshd.
  - Auto-type saved usernames and passwords only at a prompt waiting at the end of the output, not at a banner line that happens to end with a prompt-like word.
  - Ask before trusting a changed SSH host key even when an OpenSSH known_hosts entry matches the new key.
  - Wait for the connection stagger after a successful connection port probe before connecting; no wait when the stagger is 0.

- **2026-10-05**:
  - Keep running an action's commands after a Password step opens an interactive shell such as su -: the next command is sent once the new shell's prompt appears, instead of waiting forever for the first command's exit status.
  - Read whole numbers stored as JSON doubles (22.0) for ports and number settings, as the desktop editors write them.
  - When the AI assistant says a command needs approval but never proposes one, ask it once for the real proposal so the approval card appears.
  - Say whether an AI request never connected or was sent but got no reply, with the times, instead of one generic timeout message.
  - Add `FleetRunEngine` (the Fleet Runbook run: order, stagger, statuses, skips, cancellation, Standard limit) with `FleetBridge` for iOS.
  - Add `SshTunnel` (local and SOCKS5 tunnels over one SSH connection, one channel per client) and share the channel pump with `SshForward`; the bridge gains `tunnelLimitMessage`.
  - Add `FleetRun`, the Fleet Runbook statuses, messages and roll-up, plus bridge calls for iOS.
  - Add `WorkspaceBridge` (connection resolution, command expansion, validation, search, targets, defaults) for iOS, shared `connectVerified` host-key checks for SSH and file transfer, `validateConnection`, `cleanActionOutput`, `limitTerminalSelection`, and the desktop's default configuration.
  - Add shared logic every app uses instead of its own copy: a connection resolver (settings, secrets, proxy jumps, failover, Standard limits), the host key policy (ask, accept-new, strict, off), the OpenSSH option parser and keepalive/algorithm options, Standard limits, secret validation, tunnel/runbook/action validation, runbook targets, AI redaction and memory rules, sync safeguards, and persistence commands. All of it is in commonMain, so iOS can call it.
  - Remove the X11 forwarding setting from the settings schema, defaults and CSV import.
  - Move the startup-action engine (`ActionRunner`), the AI chat session and command capture, and the cloud sync engine with its crypto, backup and secret codecs into `commonMain`, behind small interfaces for crypto, HTTP, storage and timers, with Swift-friendly bridges (`AiBridge`, `SyncBridge`) for iOS. The desktop app's behaviour is the reference where the apps differed.
  - Verify proxy-jump host keys through an optional callback before authenticating to the jump host; configurable keepalive, address family and agent socket; SFTP rename/chmod/realpath, FTP rename/chmod, explicit FTPS with certificate pinning, and a multi-connection port forward.

- **2026-10-03**:
  - Check current Pro entitlement before Android saves a sync passphrase or transfers encrypted cloud settings.
  - Keep only the first host when Standard restores an Android backup with multi-host connections.
  - Reject Android CSV imports that would exceed Standard workspace limits.

- **2026-09-18**:
  - Hide internal command probes even when terminal echoes wrap or arrive in fragments.
  - Replace the existing terminal prompt when hidden command probes redraw it.

- **2026-09-11**:
  - Add MySQL settings and a shared SQL terminal for Android, iOS, and JVM.
  - Use MariaDB Connector/C on iOS and share database result formatting across platforms.
  - Honor disabled TLS for iOS database connections.
  - Forward database connections through authenticated Android SSH sessions.
  - Detect unresponsive SSH sessions with periodic keepalives.
  - Filter hidden command echoes across fragmented terminal output.

- **2026-08-26**:
  - Parse backward-compatible Text, Hidden, and Password command modes for remote actions.

- **2026-08-06**:
  - Make forced uploads always replace the cloud document, including when only the sync passphrase changes.
  - Serialize session refresh across sync clients so simultaneous background and manual requests cannot revoke the device session.
  - Preserve saved account details and the sync passphrase when session refresh fails.
