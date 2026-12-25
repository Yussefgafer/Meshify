# Feature Modules

Feature modules hold screen composables and ViewModels for Meshify. Each module depends only on `:core:*`; feature modules never depend on each other. `:app` wires them into navigation.

## Modules

### `:feature:home`

Recent chats and online peer status.

- `RecentChatsScreen.kt`, `RecentChatsViewModel.kt`, `RecentChatsUiState.kt`, `HomeComponents.kt`
- Depends on `:core:domain`, `:core:data`, `:core:ui`, `:core:common`.

### `:feature:chat`

One-on-one conversations with media attachments, reactions, replies, delete, and message status.

- `ChatScreen.kt`, `ChatViewModel.kt`, and chat UI pieces under `components/`.
- Depends on `:core:domain`, `:core:data`, `:core:ui`, `:core:common`, `:core:crypto`.

### `:feature:discovery`

Nearby peer discovery and presence from mesh transport events.

- `DiscoveryScreen.kt`, `DiscoveryViewModel.kt`, `PeerAddressFormatter.kt`
- Depends on `:core:domain`, `:core:data`, `:core:network`, `:core:ui`, `:core:common`.

### `:feature:settings`

Application settings and the developer screen.

- `SettingsScreen.kt`, `SettingsSections.kt`, `SettingsViewModel.kt`, `DeveloperScreen.kt`, `DeveloperViewModel.kt`
- Depends on `:core:domain`, `:core:data`, `:core:ui`, `:core:common`, `:core:network`.

### `:feature:onboarding`

Two-page onboarding flow for intro and permissions.

- `WelcomeScreen.kt`, `OnboardingPage.kt`, `WelcomeViewModel.kt`, `WelcomeUiState.kt`, `SkipConfirmationDialog.kt`
- Depends on `:core:common`, `:core:domain`, `:core:ui`.
- Read `feature/onboarding/AGENTS.md` before changing onboarding.

## Rules

- Follow `AGENTS.md` for code placement, logging, dependencies, and build commands.
- UI work follows `.opencode/docs/DESIGN_CONTRACT.md`.
- Tests live under each module's `src/test` and use helpers from `:core:testing`; test writing follows `.agents/skills/meshify-test-writing/SKILL.md`.
