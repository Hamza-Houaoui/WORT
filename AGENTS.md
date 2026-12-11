# AGENTS.md — MetroWinLauncher

AI agent reference for **MetroWinLauncher** (`com.metrowin.launcher`). Read this before editing code.

## 1. Project Overview

- **What**: Windows Phone (Metro / 8 / 8.1 / 10 Mobile) Start screen launcher for Android, plus built-in Metro-styled mini-apps, Action Center, and screensaver lock screen.
- **Philosophy**: Privacy-first, offline-capable, zero ads/analytics/trackers, no Google Mobile Services (GMS) required. Every permission is optional and scoped to its tile/feature.
- **License**: GPL-3.0-or-later (`LICENSE`). Fonts: Selawik (`R.font.selawik_*`, SIL OFL 1.1). Weather: Open-Meteo (CC BY 4.0). Maps: OpenStreetMap + Transitous.
- **Current Version**: `versionCode = 106`, `versionName = "26.11.5S"` (`app/build.gradle.kts`).

## 2. Tech Stack & Build Commands

- **Toolchain**: AGP `8.13.2`, Kotlin `2.3.21`, Jetpack Compose BOM `2025.10.01`, JDK 17+, Android SDK `compileSdk = 36`, `minSdk = 26`, `targetSdk = 36` (`gradle/libs.versions.toml`).
- **UI**: 100% Jetpack Compose (`compose = true`), `compose_stability.conf` for compiler stability, AIDL enabled (`shizukuservice/IShellService.aidl`).
- **Reproducible Builds**: `vcsInfo.include = false`, `dependenciesInfo.includeInApk = false` (F-Droid requirement).

```sh
./gradlew assembleDebug          # Debug APK (use -PidSuffix=.test for side-by-side install)
./gradlew assembleOptimized      # Minified release build signed with debug key
./gradlew assembleRelease        # Minified release (signed via keystore.properties if present, else unsigned)
./gradlew testDebugUnitTest      # JVM unit + Robolectric UI/screenshot tests (2g heap)
```

## 3. Multi-Module Structure (`settings.gradle.kts`)

| Module | Role | Key Packages / Files |
|---|---|---|
| `:app` | Main Android launcher, UI, mini-apps, services | `com.metrowin.launcher.*` |
| `:logic` | Pure Kotlin JVM business logic (no Android deps) | `CalcEngine`, `Checklist`, `Countdown`, `SyncCrypto`, `PhotoFraming`, `WhenParser`, `RefreshRate`, `NavButtons` |
| `:parsers` | Pure Kotlin shell/system output parsers + tests | `BatteryDumps`, `DeviceMonitor`, `WifiShell`, `WifiShellTest` |
| `:tile-sdk` | Public SDK for 3rd-party apps to publish Live Tiles | `com.metrowin.launcher.tilesdk.MetroTile` |
| `:sample-tile` | Example app demonstrating `:tile-sdk` | `com.metrowin.sampletile.SampleActivity` |
| `:benchmark` | AndroidX Macrobenchmark startup tests | `StartupBenchmark` |

## 4. Core Entry Points & State Flow (`:app`)

- `MetroApp.kt`: `Application` class.
- `MainActivity.kt`: `HOME` launcher activity. Handles edge-to-edge, refresh rate (`RefreshRate`), burn-in shift (`BurnInShift`), intent routing, cold-start frame timing (`PerfJournal`), and hosts `LauncherApp(viewModel)`.
- `LauncherApp.kt`: Root Composable (~2400 lines) wiring `LauncherViewModel`, `MetroTheme`, horizontal pager (Start Screen <-> App List), Action Center overlay, tutorial, dialogs, and toast host (`MetroToastHost`).
- `LauncherViewModel.kt`: Central `ViewModel` (~150KB) coordinating `SettingsStore`, `TileStore`, `AppRepository`, `LiveTiles`, `WeatherController`, `SearchController`, `BackupController`, `UpdateController`, and `VolumeHudController`.

## 5. Start Screen & Live Tile System

- **Models** (`model/Models.kt`, `model/TileState.kt`):
  - `TileSize`: `Small` (1x1), `Medium` (2x2), `Wide` (4x2), `Large` (4x4).
  - `TileStyle`: `Standard` (flip), `Iconic` (icon + large counter), `Cycle` (fading photos), `Collection` (collage).
  - `StartEntry`: sealed interface for `Tile` and `Folder`. Supports per-tile custom ARGB `color` (or `0` for theme accent) and `group` header.
- **Grid & Pages**: `TileGrid.kt`, `StartPages.kt` (up to 3 Start pages), `StartLayouts.kt` (named layouts: Home/Work/Travel), `StartBackground.kt` (parallax wallpaper + `DominantColor` accent extraction), `StartEntries.kt`, `AddTileDialogs.kt`.
- **Live Tiles**:
  - `data/LiveTiles.kt` & `data/ExtraTiles.kt`: Flip/slide content only when pinned. Built-in sources: Calendar, Photos, People, Missed Calls, Weather, Battery, Flashlight, Steps, MoonPhase, WorldCities, StorageAndAlarm, NewsFeed, Finance, Music, plus notification-driven live tiles for external apps.
  - `data/ThirdPartyTiles.kt` & `data/TilePublishProvider.kt`: External apps push title/text/counter to **only their own** tile (verified via calling UID/package, permission `PUBLISH_TILE`).
  - `data/WidgetService.kt`: Android `AppWidgetHost` integration.

## 6. Theme & Visual System (`ui/theme/`)

Three distinct looks (`ThemeStyle`), controlled via `MetroTheme(...)` in `Theme.kt`:

1. **Classic** (`ClassicStyle` in `Style.kt`): Flat Windows Phone Metro. `RectangleShape` everywhere, `6.dp` tile gap, `MetroFont` (Selawik Light/Regular/SemiBold).
2. **Glass** (`GlassStyle` in `Style.kt`): Frosted rounded glass over glowing backdrop. `26.dp` tile corners (`14.dp` small), `9.dp` tile gap, `FontFamily.SansSerif`.
3. **Droid** (`DroidStyle` in `Style.kt`): Material You tonal containers + `4.dp` elevation. `28.dp` tile corners (`18.dp` small), `8.dp` gap. Uses `rememberDroidPalette()` (`Palettes.kt`): system wallpaper shades on Android 12+ (`SystemTonal`) or CIE Lab bisection from seed accent (`SeedTonal`).

**Key Theme Primitives**:
- `MetroColors` (`DarkColors` `#000000`, `LightColors` `#FFFFFF` / `#212121`, `onTile()` forces white/tileContent ink).
- `MetroAccents`: 21 Windows Phone 8.1 accent colors; `DefaultAccent = 0xFF1BA1E2` (cyan).
- `ThemeMode`: Dark, Light, System, Schedule (hourly), Sun (sunset-to-sunrise).
- `AccentScope`: Replaces accent with neutral grey when tile coloring is disabled.
- `LocalMetroColors`, `LocalAccent`, `LocalStyle`, `LocalOled` (pure black), `LocalReduceMotion`, `LocalHighContrast`, `LocalTiltStrength`, `LocalParallaxSpeed`, `LocalPagePadding`, `LocalActionBar`, `LocalHubHeadings`.
- `AppFonts.kt`: Custom user font loading. `ThemeCodec.kt`: Export/import shareable theme files.
- `IconPacks.kt` / `IconLoader.kt`: ADW/Nova/Apex/Smart/Go icon pack support.

## 7. Built-in Mini-Apps (`com.metrowin.launcher.*` + `ui/mini/`)

All mini-apps share `MetroTheme` and turnstile/expand animations (`ui/anim/`):

- **Communication**: `dialer` + `calls` (Phone, SmartDial T9, call screen), `people` (People hub, birthdays, history), `messages` (SMS/MMS bubbles, `Sms*Receiver`), `mail` (`android-mail` IMAP/SMTP, `MailIdleService`).
- **Productivity**: `calendar` (month/day views), `notes` (text + sketch canvas), `todo` (reorderable checklists), `recorder` (`RecorderService` + waveform), `calculator` (uses `:logic` `CalcEngine`), `wallet` (loyalty cards + `zxing-core` barcode scanner).
- **Media & Info**: `photos` (albums, EXIF, viewer), `music` (Now Playing queue/controls), `news` (RSS/Google News), `ui/weather` + `Weather.kt` (Open-Meteo forecasts, AQI, pollen), `files` (`FilesWorkService`, `commons-compress` + `xz` for 7z/archives).
- **Maps** (`maps/`): `osmdroid` + OpenStreetMap + Nominatim + Transitous public transit (`TransitAlarmReceiver`). Strict offline/privacy gates (`SafeHttp.kt`).
- **F-Droid Client** (`fdroid/`): Signed index verification, `FdDownloadService`, optional Shizuku silent install (`AppUpdateInstall.kt`).
- **System Tools**: `shizukuterminal` + `shizukuservice` (AIDL `IShellService`, BatteryDoctor, DeviceStats, terminal), `systemsettings` (Metro settings hub).

## 8. System Features, Search & Persistence

- **Action Center & Notifications** (`ui/actioncenter/`, `notifications/`, `data/QuickActions.kt`): Quick toggles (Wi-Fi, Bluetooth, brightness, volume, flashlight), notification grouping/reply/snooze, optional Metro banner & fingerprint-swipe accessibility service.
- **Lock Screen & Kids** (`ui/lock/`, `ui/kids/`): Screensaver-based Metro lock screen, Glance screen (anti-burn-in), charging animations, Kids Corner, work profile & Android 15 Private Space (`Profiles.kt`).
- **Gestures & Recents** (`gestures/`, `ui/gesture/`, `recents/`): Configurable double-tap, two-finger swipes, predictive back, custom nav bar (`NavBarOptions.kt`), Metro task switcher (`RecentTasks.kt`, enhanced by Shizuku).
- **Search & Voice** (`SearchController.kt`, `SearchIndex.kt`, `AppSearch.kt`, `GlobalSearch.kt`, `QuickAnswers.kt`, `ui/voice/`, `VoiceCommands.kt`): Fuzzy/initials app search, unit/currency/date quick answers, web search engines, on-device EN/IT voice commands.
- **Persistence & Sync**:
  - `SettingsStore.kt` & `SettingsCodec.kt`: All launcher preferences + serialization.
  - `BackupController.kt`, `LayoutBackup.kt`, `SyncEngine.kt`, `SyncCrypto.kt`: Manual/scheduled SAF folder backups and cross-device encrypted sync (AES-256-GCM + PBKDF2-SHA256).
  - `AtomicEncryptedFile.kt`, `SecureStore.kt`: Encrypted local storage.

## 9. Testing & Docs

- **Tests**: Extensive JVM unit + Robolectric UI/screenshot tests in `app/src/test/java/com/metrowin/launcher/` and `parsers/src/test/`.
- **Full Italian Reference**: `docs/DOCUMENTAZIONE.md` (exhaustive feature, permission, and architecture docs) + `docs/tecnico-mappe.md`, `docs/supertile-editor.md`, `docs/shizuku-user-service.md`.
