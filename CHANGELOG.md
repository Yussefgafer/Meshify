# Changelog

## V1.1.6 (Unreleased)

- [Feat] Onboarding is now two pages (Intro, then a grouped Permissions page with per-permission Grant buttons); Settings gains a Permissions section with live grant state and a system-settings action for permanently denied permissions, and the app no longer prompts for permissions automatically after onboarding.
- [Feat] Peer key change recovery: when a peer advertises a different encryption or signing key, the rejected keys are held as one pending change and a chat dialog lets the user accept the new key or keep the current one; accepting updates both keys together.
- [Feat] Typing indicator in the chat top bar, driven by shared LAN and BLE typing state with send, stop, and idle-timeout clearing.
- [Feat] In-flight uploads can be cancelled from the progress row; cancellation stops the file read and marks the message failed.
- [Feat] Tapping a chat search result jumps to the message in the conversation and briefly highlights it.
- [Feat] Tapping a message opens an anchored action card beside it with a scrollable quick-reaction row and icon-only Reply, Copy, and Delete for Everyone actions; the double-tap inline picker and Delete for Me in the single-message menu are removed.
- [Feat] Delete-for-me is reversible through an Undo snackbar; delete-for-everyone remains immediate.
- [Feat] Peer avatars from `avatarHash` appear in recent chats and the chat top bar, and swap from initials to photo when the image arrives.
- [Feat] The chat composer uses the system Photo Picker with multi-select for images and videos, staging selections in order and reporting unreadable or over-limit items without storage permissions.
- [Security] Encrypted messages are bound to sender, recipient, message id, and protocol version, and signed with the device ED25519 key; forged, unsigned, or tampered messages are dropped without an ACK.
- [Security] Peer keys are pinned on first receipt; changed keys require explicit confirmation, and keyless handshakes cannot clear a pinned key.
- [Security] The public key store accepts only ECIES public keysets and rejects private or non-hybrid keys.
- [Security] Room data is encrypted at rest with SQLCipher; the database passphrase is wrapped by an Android Keystore key, excluded from backup and device transfer, and a legacy plaintext database is deleted on first encrypted open.
- [Security] Failed decryption shows a snackbar and keeps the marked message row; an unavailable device key shows a persistent chat banner and blocks send and retry until the app restarts with a working Keystore.
- [Security] Pinned peer public keys persist across restarts, excluded from backup and device transfer; differing keys still require explicit confirmation.
- [Fix] LAN NSD registration no longer advertises a renamed duplicate service; duplicate service names normalize to one peer id and self-discovery is rejected in all callbacks, preventing self-peer and self-chat entries.
- [Fix] Reply notifications use an explicit receiver and a mutable `PendingIntent`, and the reply HMAC key is created through `AndroidKeyStore`, so inline replies no longer break incoming message saves on Android 14 and later.
- [Fix] Outbound LAN sockets now read replies, so handshake answers, ACKs, and PONGs arrive on the same connection.
- [Fix] TEXT messages always encrypt and fail closed when the cipher or peer key is unavailable; the plaintext path, consent dialog, and `forceUnencrypted` switch are removed and the wire format is V6.
- [Fix] Device identity fails closed when Android Keystore cannot load the encryption or signing key, with a localized error.
- [Fix] LAN handshakes are answered exactly once at the source address, fixing key exchange and the permanent key-pending state.
- [Fix] BLE carries the shared encryption handshake on connect and in replies; the silent-peer downgrade to encryption-unsupported is removed.
- [Fix] V1.1.5 handshake compatibility uses the existing `Handshake.version` marker, malformed handshakes are ignored without changing key state, and lost replies get one bounded retry.
- [Fix] BLE duplicate peer rows and re-discovery after disconnect are fixed; disconnect emits `DeviceLost` before clearing aliases.
- [Fix] A keystore read failure skips the keyless handshake instead of overwriting the receiver's stored key.
- [Fix] Sends wait at most 1.5s for a peer key, return the pinned key when the wait races a handshake, and report failures instead of leaving an un-rolled-back placeholder.
- [Fix] Send and reply errors use localized messages instead of internal English text with peer ids.
- [Fix] Failed-decryption messages are visibly marked in the chat, chat list, search, reply preview, and quoted preview; Room migrations v9 and v10 add the persisted failure state.
- [Fix] Album messages no longer crash the chat list due to a nested lazy grid.
- [Fix] Opening Settings no longer crashes while the device identity is being loaded.
- [Fix] The chat composer shows a message placeholder when empty and uses the caption placeholder only when media is staged.
- [Fix] Discovery rows show a clean peer address or a friendly local-network label without the IPv6 zone suffix, on one line clear of the transport badge.
- [Fix] Home swipe rows clamp the animated corner radius to zero so spring overshoot when a chat changes position no longer crashes.
- [Fix] Inline reply notifications finalize the original message notification in place, replacing the reply spinner with the sent state or a retryable error instead of posting a second stale notice.
- [Perf] Device identity public keys are exported once and cached instead of serialized on every handshake.
- [Refactor] The peer key store uses 64 striped locks so lock memory stays bounded.
- [Refactor] Send-path exceptions now live in `:core:data`, leaving `:core:crypto` with cryptographic errors only.
- [Refactor] LAN and BLE share one `HandshakeProtocol`.
- [Refactor] Removed the unused forwarding feature and its duplicated send pipeline.
- [Chore] Tink hybrid and signature configs are registered explicitly at app startup.
- [Chore] Removed the DEV/TEST-only `feature:real-device-testing` module and its navigation and settings entry.
- [Build] Gradle 9.9.4, AGP 9.5.3, Kotlin 2.5.0, and latest stable dependency versions; `compileSdk` 37.2 and `targetSdk` 37.
- [Build] JDK 27 toolchain across all modules and CI; Java and Kotlin bytecode target 26.
- [Build] Debug APKs include the x86_64 ABI for emulator testing.
- [Build] Gradle daemon heap is capped at 1 GB, Kotlin compiles inside the daemon, and at most two test tasks per build run at once so builds leave memory for the desktop; the daemon stops after two idle minutes.
- [CI] Build workflow hardened: `contents: write` limited to the release job, release signing only on `v*` tags, explicit failure on missing signing secrets or a missing signed APK, tag-to-`versionName` verification, and robust non-empty release-note extraction.
- [CI] GitHub releases attach only the signed release APK; the debug APK is published as a workflow artifact.
- [Docs] Domain, crypto, and handshake comments now describe message encryption accurately.
- [Docs] Removed the internal UI design contract from the public repository; it stays local for development.

## V1.1.5 - 2026-09-09

- [Feat] End-to-end encryption for text messages: new `:core:crypto` module with Tink hybrid keysets, peer public-key pinning, LAN handshake key exchange, and a V4 wire format with an encryption flag.
- [Fix] Pending-message retries preserve cached ciphertext in `PendingMessageEntity` (Room migration 7 to 8) instead of re-encrypting.
- [Fix] Peer key store operations are serialized per peer so handshake races cannot leave a peer both keyed and unsupported.
- [Refactor] Dead-peer detection extracted from the LAN transport into `FailureTracker`.
- [Fix] ReplyReceiver inline-reply errors are always surfaced as localized notifications and do not crash when the app context is unavailable.
- [Fix] Failed transport sends are marked `FAILED` and queued for retry.
- [Fix] RSSI offline detection handles non-physical positive values; APK MIME detection returns `APK`; reaction send failures propagate instead of reporting success.
- [Build] Java 21 toolchain unified across all modules.
- [Fix] Discovery no longer keeps an orphan BLE peer after re-keying; BLE scan failures and transient transport errors are surfaced.
- [Fix] MULTI_PATH deduplicates incoming payloads by `payload.id`.
- [Fix] Discovery seeds its peer list from a replayable `StateFlow` so returning to the screen does not blank it.
- [Fix] BLE status sheet reflects actual runtime state; the discovery spinner ends on the first peer with a 2-second fallback.
- [Fix] Phantom BLE `ConnectionLost` events for never-established peers are suppressed.
- [Fix] Onboarding Bluetooth permission card is shown only on Android 12 and above.
- [Fix] BLE start failure releases its scope and connection pool; reassembly timeout raised from 5s to 30s.
- [Fix] Onboarding skip always shows confirmation, the pre-Android 12 location label is correct, the permission card consumes taps, and granted permissions reach the summary.
- [Fix] Permission flow state survives activity recreation, preserves `AlreadyGranted` and `Skipped`, does not double-advance after restore, and the Allow button is no longer dead.
- [Fix] Onboarding completion reliably starts `MeshForegroundService` and survives composition disposal.
- [Fix] BLE toggle respects runtime Bluetooth permissions, the settings ViewModel receives `TransportManager`, and BLE self-heals after a system Bluetooth toggle.
- [Fix] BLE GATT server rate-limits per-peer writes and releases the prior server on restart.
- [Fix] BLE chunk ids are 64-bit, avoiding collisions in reassembly.
- [Fix] Fixed permission flow pager compilation, a `MainActivity` syntax error, and pager state duplication; pager state is the single source of truth.
- [Refactor] Renamed `PermissionChecker` to `WifiPermissionChecker` to match its LAN-only scope.
- [Chore] Removed unused imports, dead strings, dead BLE connection methods, and the unused location permission label.
- [CI] CI validates lint and unit tests before building APKs and gates releases on the build.

## V1.1.4 - 2026-08-27

- [Fix] Real-device testing harness collectors are torn down on timeout and use a stable event flow.
- [Fix] TransportManager registers transports safely and forwards events without gaps during transport swaps.
- [Fix] BleScanner uses a stable shared discovery flow and marks scan state safely across restarts.
- [Fix] Startup DI no longer blocks on reading the display name; BLE reads it lazily in `start()`.
- [Fix] BLE transport uses sequential acknowledged writes with a send timeout, waits for negotiated MTU readiness, keys chunking per message, and rejects incomplete frames.
- [Fix] BLE connection teardown is idempotent, the connection pool is thread-safe with correct idle eviction, and sends are serialized per peer.
- [Fix] BLE peer identity resolves to the real mesh id, the GATT server refuses double-start and tracks negotiated MTU, and stale scan results expire.
- [Fix] Permission prompts no longer fire on cold start; fine location is scoped to Android 11 and below; over-claimed BLE capabilities are removed.
- [Fix] Removed the Credentials row and its dialog; tapping the device ID pill copies it with a localized confirmation.
- [Fix] Language switching applies the stored locale reliably without racing activity recreation.
- [Perf] Attachment picking reads URI bytes off the main thread with a staging indicator.
- [Perf] Incoming payloads are ingested with bounded parallelism so media writes do not stall text messages.
- [Perf] Video bubbles use a tap-to-play placeholder instead of creating an ExoPlayer eagerly.
- [Perf] Swipe-to-delete progress updates are quantized to 10 steps.
- [Fix] Auto-scroll only forces to the bottom on first load or when the user sends a message; history paging does not yank the view.
- [Fix] LAN recovers from Wi-Fi transitions, refreshes NSD registration, and updates changed peer addresses.
- [Fix] Tapping a message notification opens the corresponding chat.
- [Fix] BLE events reach ingestion, incoming payloads use the sender mesh id, replies and ACKs translate back to live connection keys, and stale GATT entries no longer block reconnects.
- [Fix] Notification settings are enforced and sound/vibration toggles select the matching channel variant.
- [Fix] Retry on a failed-reply notification preserves the reply text and uses localized errors.
- [Fix] Transport errors no longer blank the discovery screen; scanning termination and refresh state are deterministic.
- [Fix] Swiping the app from Recents no longer stops the mesh service.
- [Fix] Album sends mirror attachment status on the parent message and no longer repeat identical labels.
- [Fix] Unread badges are preserved and incremented atomically over upserts and clear live while a chat is open.
- [Fix] Incoming message row and chat preview are written in one transaction.
- [Fix] Forwarding to an offline peer queues retryable entries, and exhausted retries keep the only copy of outgoing media.
- [Fix] Offline queued TEXT and file messages serialize and replay the real wire payload and staged bytes.
- [Fix] Removed destructive migration fallback so missing migrations fail loudly.
- [Fix] Truncated frames are rejected; keep-alive pings use the framed send path; file size limit matches the protocol cap.
- [Fix] LAN transport survives stop/start cycles and connection pool replacement no longer leaks sockets or permits.
- [Perf] Chat uses windowed paging with 100-message pages, batched album attachment queries, batched reply previews, and stable list item keys.
- [Fix] Removed double payload ingestion between the foreground service and the app.
- [Fix] Socket read timeout is above the keep-alive interval; dead-peer detection uses a rolling 5-failures-in-60s window.
- [Fix] Removed ghost system peers, the RSSI estimator that corrupted the wire protocol, and the file marker probe that consumed frame prefixes.
- [Fix] Envelope deserialization validates lengths before allocation, file names are sanitized against path traversal, and failed-send Retry replays the original message.
- [Fix] Splash screen is dark on all Android versions and the launcher icon uses the Meshify chat-bubble adaptive icon.
- [Chore] Removed dead `ParallelFileTransfer` and unused socket wrappers.
- [Docs] Clarified that `bleEnabled` is a preference and live GATT state is tracked by the transport.

## V1.1.3 - 2026-07-22

- [Feat] New MD3E design system in `core:ui`: foundational shape, spacing, and elevation tokens plus shared settings, dialog, and switch components.
- [Feat] Settings screen migrated to the MD3E components with haptic feedback and animated switches.
- [Feat] Accent color picker generates the full Material 3 scheme from the selected seed with dynamic color off.
- [Feat] Font size setting now scales all typography.
- [Fix] Removed the backup settings entry that discarded exports and had a stub import.
- [Fix] Developer screen uses localized strings and a standard Scaffold snackbar host; unsafe `!!` operators in settings were replaced.
- [Refactor] Removed legacy unused design-config settings and dead settings components.
- [Chore] Updated Material 3, added MaterialKolor, enabled `buildConfig`, and kept Developer tools and real-device testing debug-only.
- [Chore] Removed tracked docs files and stray QWEN notes from source directories.
- [Docs] Updated project documentation and design-system notes.

## V1.1.2 - 2026-07-22

- [Feat] Replaced the legacy theme with the PixelPlayer-inspired MD3E design language: vibrant palette, rounded variable font, 8/16/24dp shapes, and status bar styling.
- [Feat] Settings rebuilt with single-responsibility sections, dedicated dialog and sheet files, and a visual makeover; Developer ViewModel split into its own file.
- [Feat] Added a generic file picker to the chat input bar.
- [Fix] Replies show the actual quoted message text or a localized unavailable label.
- [Fix] Search results label the sender as "You"/"أنت", start at the top, and the search bar is no longer hidden by the keyboard.
- [Fix] Copy and forward actions show success snackbars and per-peer failure details; send failures preserve the input text and show a Retry action.
- [Fix] BackHandler draft-discard uses the live input text and a 1024-character threshold; sent text no longer reappears in the input.
- [Fix] Attachment URI reading streams in 8KB chunks and enforces `MAX_FILE_SIZE_BYTES`; upload cancellation cancels the running job.
- [Fix] Chat scroll-to-bottom is driven by a single state instead of conflicting effects.
- [Fix] Settings DataStore failures show an error snackbar; settings mutators handle errors.
- [Fix] Discovery shows transient transport errors in a snackbar, reports a blank peer id as an error, retries after load failure, and reflects scanning state correctly.
- [Fix] Permission flow tracks `Skipped` and `AlreadyGranted`.
- [Fix] `sendSystemCommand` no longer crashes without a transport; `selectBestTransport` returns null instead of throwing; `sendGroupedMessage` sends every attachment.
- [Fix] `sendFileWithProgress` saves the sender's media path without reverting `SENT` to `QUEUED`.
- [Fix] Improved message status handling, per-message delete failures, reaction errors, peer name parsing, and date formatting thread safety.
- [Fix] BLE GATT client rejects payloads over MTU instead of truncating.
- [Fix] Removed dead pagination state and dead chat viewmodels; removed unused code across core modules, `feature:help`, and the app module.
- [Chore] Updated dependencies, compile SDK 37, Gradle 9.4.1, Android Gradle Plugin 9.2.1, and Kotlin 2.4.0; removed Paging and unused dependencies.
- [Chore] Documented the codebase, cleaned `.gitignore`, and added `CHANGELOG.md`.
- [Perf] Upload progress observes with `WhileSubscribed(5000)` to stop the ticker when the UI is not watching.
- [CI] Build workflow uses build cache, parallel lint and APK build, and cancels superseded runs.
- [Test] Removed the legacy unit tests in preparation for a new test suite.
