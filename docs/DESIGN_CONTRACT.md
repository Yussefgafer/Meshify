# Meshify Design Contract (MD3E)

This is the **single source of truth** for UI decisions. If a screen needs a
control, use the shared component that implements these rules. Do not invent a
new shape, background, popup, or selection pattern in a feature module.

Read this before writing or reviewing any Compose screen in this repo.

---

## 1. Corners and press morph (decided, not negotiable)

- Resting state: **outer radius 28dp, inner seam radius 8dp**. Position inside
  a group is **derived automatically**: `DxSettingsSection` provides a
  `DxSettingsGroupState`, each row registers itself via
  `rememberDxSettingsRowPosition()`, and the order among registered rows decides
  the corners. Never pass `First`/`Last` manually — hiding a row must re-round
  its neighbour on the next recomposition.
- On press, the **inner radius morphs 8dp → 28dp** (toward a pill) with a
  `MaterialTheme.motionScheme.fastSpatialSpec()`; the outer radius stays 28dp.
  The row also scales to `0.97f`. Both changes are symmetric on the two ends of
  the row and driven by `rememberPressedRowShape` in `core:ui`
  (`DxSettingsItem.kt`).
- **Never sharpen on press. Never change corners on hover/focus.** Focus is a
  state layer (`stateLayer`), not a shape change. There is no hover-driven
  corner animation anywhere in this app.
- Selected controls are filled with `secondaryContainer` / `primaryContainer`
  and `on*` content. **No white selected fill.** A selected state is a color
  change, not a brightness jump.

## 2. Surfaces, containers, spacing

- Screen background: `surface`. Group container: `surfaceContainer`.
  Rows inside a group: `surfaceContainerHigh` (one tone above, no border).
- A group is a padded container: 8dp padding around the rows, 2dp seams between
  them. A row must never look like a background painted directly on the screen.
- No bordered cards, no card-inside-card, no `HorizontalDivider` between
  grouped rows. One emphasized title per screen; everything else regular.

## 3. Popups (dialogs and sheets)

- No plain `AlertDialog` for choosing an option and no transparent `Surface`
  rows with bold-only selection.
- Every popup is an MD3E card: pinned header (one emphasized title), a
  **connected option group** (shapes by position, 2dp gaps, no dividers), and
  pinned **pill buttons** (`ButtonDefaults.shapes()`) at the bottom.
- Selection is shown by filled `secondaryContainer` + a trailing check, not by
  bold text alone. The destructive action is last and `error`-tinted.
- Use `MeshifySelectionDialog` / `MeshifyTextInputDialog` from `core:ui`
  (both built on the private `MeshifyDialogCard` in `MeshifyKitDialogs.kt`);
  do not build a new dialog in a feature module.

## 4. Avatars

- Avatars use an **MD3E `MaterialShapes` polygon** (`DxPolygonShape`) with a
  deterministic shape per peer. No circle mask on a squarish image.
- Setting a photo always exposes a **remove action**. There is no path that
  writes an avatar without a way to clear it.
- Image content is clipped by the polygon itself; no nested circular mask.

## 5. Inline controls — no dialog for simple choices

Single-purpose choices and short text edits live **inside the row**, not in a
dialog or sheet:

| Setting | Inline control |
|---|---|
| Display name | `BasicTextField` in the row, debounced 300ms before DB write |
| Theme mode | 3 connected icon-only `ToggleButton`s, `secondaryContainer` selected |
| BLE transport mode | 2 connected icon-only `ToggleButton`s; row hidden when Bluetooth is off |
| Language | 2 connected icon-only `ToggleButton`s (EN / ع) |
| Font size | MD3E `Slider` in the row, debounced 300ms before DB write |

Only genuinely multi-field or destructive flows keep a dialog/sheet.

## 6. Debounce rule

Inline edits never write on every keystroke or every slider tick. Use a single
`LaunchedEffect(value)` with `delay(300)` and cancel-on-change. The local draft
is `rememberSaveable` so rotation never loses typing. Validation failure keeps
the draft visible and surfaces an error; it never silently drops input.

## 7. RTL and accessibility

- Directional icons use `Icons.AutoMirrored.*`; connected corners use
  `topStart`/`bottomStart` so they mirror automatically.
- Icon-only controls have an unambiguous `contentDescription` equal to their
  visible label, so tests and TalkBack agree.
- Reduced motion: shape morphs become instant; a state is never conveyed by
  animation alone.

## 8. Enforcement checklist (finish gate)

Before calling a UI task done, verify:

- [ ] No `RoundedCornerShape(...)` with literal dp in a feature module.
- [ ] No `tween(`/`spring(` with hand-written durations in a feature module.
- [ ] No `AlertDialog` built in a feature module for choosing an option.
- [ ] No selected fill of `white`/`onPrimary` where `secondaryContainer` exists.
- [ ] No `HorizontalDivider`, no card-in-card, no transparent row background.
- [ ] Every avatar has a clear/remove path.
- [ ] Every inline edit is debounced and `rememberSaveable`.
- [ ] Press changes corners toward the pill, symmetric, never sharper; no hover shape change.
- [ ] `./gradlew testDebugUnitTest assembleDebug lintDebug` passes.

If a rule cannot be followed, record the exception in this file with a reason
before writing the code. Silence is not an exception.
