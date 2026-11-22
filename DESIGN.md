# Design System — VSCodium Instance Hub

Calm, flat Material 3 UI tokens shared across Hub List, Empty State, Instance Editor, Dialogs, and the In-Editor Exit Prompt. Follows system light/dark mode automatically (`isSystemInDarkTheme()`).

## Color Tokens

| Role | Dark Hex | Light Hex | Usage |
| :--- | :--- | :--- | :--- |
| `background` | `#0F1115` | `#F6F8FB` | Screen background, sticky bar fill, TopAppBar fill |
| `surface` | `#171A21` | `#FFFFFF` | Instance rows, menus, dialogs, Exit Prompt sheet |
| `field` (`surfaceVariant`) | `#1E222B` | `#EFF2F7` | Tonal filled text fields (`Name`, `Start folder`, JSON, Env, Memory, Extensions) |
| `tonalContainer` | `#252C38` | `#E3EAF6` | Tonal buttons (`Browse` in Editor, `Stay` default action in Exit Prompt) |
| `outline` | `#2A2F3A` | `#D4DAE4` | `1dp` flat borders on rows, menus, dialogs, bottom divider |
| `text` (`onSurface`) | `#E8EAED` | `#111418` | Primary labels, instance names, field input text |
| `secondaryText` (`onSurfaceVariant`) | `#9AA0AA` | `#525B69` | Folder paths, section labels, field helper text, empty state |
| `accent` (`primary`) | `#5B9DFF` | `#1E5ECC` | `New instance` FAB, `Save`/`Leave` filled CTA, `"Running"` indicator, focused field accent |
| `onAccent` (`onPrimary`) | `#0B111E` | `#FFFFFF` | Label/icon on solid accent buttons and extended FAB |
| `danger` (`error`) | `#F28B82` | `#C5221F` | Strictly restricted to `Delete` menu item, Delete confirmation action, `Stop instance` Exit Prompt action, and inline validation errors |

## Verified WCAG Contrast Ratios

Minimum requirements: `>= 4.5:1` for normal body/secondary text (`12sp`–`16sp`), `>= 3.0:1` for large text (`22sp`). All pairs exceed `4.5:1`:

| Foreground / Background Pair | Dark Ratio | Light Ratio |
| :--- | :--- | :--- |
| `text` on `background` | `15.68:1` | `17.36:1` |
| `text` on `surface` | `14.45:1` | `18.47:1` |
| `text` on `field` | `13.21:1` | `16.46:1` |
| `secondaryText` on `background` | `7.18:1` | `6.45:1` |
| `secondaryText` on `surface` | `6.62:1` | `6.86:1` |
| `secondaryText` on `field` | `6.05:1` | `6.12:1` |
| `accent` on `surface` | `6.39:1` | `5.95:1` |
| `onAccent` on `accent` | `6.93:1` | `5.95:1` |
| `text` on `tonalContainer` | `11.65:1` | `15.27:1` |
| `danger` on `surface` | `7.29:1` | `5.80:1` |

## Typography & Geometry

- **Type**: System sans (`FontFamily.SansSerif`), Monospace (`FontFamily.Monospace`) for `Settings JSON`, `Environment variables`, and `Pre-installed extensions`.
- **Scale**: Title `22sp` Medium; Body `16sp` Regular; Secondary `14sp` Regular; Section label `12sp` Medium (sentence case, no all-caps).
- **Spacing**: `4dp` / `8dp` grid, `16dp` page horizontal padding, `640dp` max content width centered in landscape/tablets.
- **Radii & Depth**: `12dp` for rows/cards/fields/menus/dialogs, `20dp` for buttons/FAB; `0dp` elevation/shadow/glow, `1dp` `outline` border.
- **Touch Targets & Resilience**: Minimum `48dp` touch targets; edge-to-edge system bar, display cutout, and IME insets handled; tested up to `200%` font scale and rotation without clipping or lost input.

## Design Decisions & Deviations

- Dark solid-button text uses `#0B111E` on `#5B9DFF` (`6.93:1` contrast) instead of white (`2.81:1`) to satisfy `>= 4.5:1` accessibility contrast.
- Fixed palette tokens disable `dynamicColorScheme` on Android 12+ so calm slate `#0F1115`/`#171A21`/`#1E222B`/`#2A2F3A` surfaces remain consistent across devices.
- Exit Prompt uses `ModalBottomSheet` (`surface`, `1dp` top outline, no drag handle decoration) styled with identical Hub tokens instead of adding a bespoke overlay language.

## Workbench & Terminal Extension Tokens

Added strictly for workbench code canvas, diff/git states, and touch scrolling without breaking Hub palette identity:

| Role | Dark Hex | Light Hex | Rationale & Mapping |
| :--- | :--- | :--- | :--- |
| `editorCanvas` | `#0F1115` | `#FFFFFF` | Code editor & terminal surface (`editor.background`, `terminal.background`, matches dark `background` / crisp paper light) |
| `selectionFill` | `#25354D` | `#D7E3F7` | Active list/editor selection (`list.activeSelectionBackground`, `editor.selectionBackground`; `>= 9.4:1` text contrast) |
| `success` | `#7EE787` | `#1A7F37` | Git added/staged indicators (`gitDecoration.addedResourceForeground`, terminal ANSI green; `11.8:1` dark, `5.0:1` light) |
| `warning` | `#F2CC60` | `#9A6700` | Git modified/warning status (`gitDecoration.modifiedResourceForeground`, `editorWarning.foreground`; `11.5:1` dark, `4.8:1` light) |
| `focusRing` | `#5B9DFF` | `#1E5ECC` | Keyboard/touch focus outline (`focusBorder`, `sash.hoverBorder`, `progressBar.background`; aliases `accent`) |

## Cross-Layer Token Mapping

- **Android Compose (`HubTheme.kt`)**: `DarkHubColors` / `LightHubColors` (`HubTokens.colors`) for Hub, Editor, Exit Prompt, Dialogs, and `TouchAccessoryBar`.
- **Android WebView HTML (`WorkbenchHtmlRenderer.kt`)**: Loading and diagnostic error pages use `DarkHubColors` / `LightHubColors` matching active mode (`#0F1115` / `#171A21` / `#5B9DFF` / `#F28B82` dark; `#F6F8FB` / `#FFFFFF` / `#1E5ECC` / `#C5221F` light).
- **VSCodium Themes (`assets/extensions/vscodium-mobile-themes/`)**: `VSCodium Mobile Dark` and `VSCodium Mobile Light` map chrome (`sideBar.background`, `panel.background`, `titleBar.activeBackground`, `statusBar.background`, `tab.*`, `input.background`, `dropdown.background`, `quickInput.background`, `editorWidget.background`) directly to `surface`/`field`/`background`/`outline`/`accent`.
- **CSS Layer (`assets/shim/workbench-mobile.css`)**: Consumes `--vscode-*` CSS custom properties exclusively (zero hardcoded theme hex values) and clamps hover/dialog/palette/settings containers within viewport bounds with no `backdrop-filter` and no decorative shadows.
