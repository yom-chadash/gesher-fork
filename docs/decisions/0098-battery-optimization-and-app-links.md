# 0098: Battery optimization exemptions and app links, decided in the Control Center

Status: proposed, 2026-11-28. Extends ADR 0087 (Settings screens and special access).

## Context

Aurora Store 4.8.4 (`com.aurora.store`, its onboarding `PermissionProvider`) asks for five
permissions. Three already worked on Gesher (install unknown apps, all files access,
notifications). Two could not be granted:

- **Background downloads** (`DOZE_WHITELIST`): Aurora opens
  `Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` for `package:com.aurora.store` and
  then reads `PowerManager.isIgnoringBatteryOptimizations`. Its update worker installs
  updates in the background only when that answers true. `SettingsIntents` already sent
  the request to the app's details in the Control Center, but there was no switch, and
  `DeviceIdleController` answered false for every package.
- **App links** (`APP_LINKS`): Aurora opens `Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS`
  and then requires `DomainVerificationManager.getDomainVerificationUserState` to report
  `play.google.com` and `market.android.com` as `DOMAIN_STATE_SELECTED`. Gesher's service
  answered null for every package, and web link resolution ignored app link approval: the
  first installed app with a matching http(s) filter received the link, which no Android
  12+ device does.

Android 16 sources (android-16.0.0_r4): `PowerManager.isIgnoringBatteryOptimizations`
is `PowerExemptionManager.isAllowListed(pkg, true)`, i.e.
`IDeviceIdleController.isPowerSaveWhitelistApp`. Settings'
`RequestIgnoreBatteryOptimizations` asks the user, writes the user allowlist
(`BatteryOptimizeUtils` MODE_UNRESTRICTED) and sets no activity result. The user allowlist
is keyed by package name, survives updates and is removed on a non-replacing
`ACTION_PACKAGE_REMOVED`; changes broadcast `ACTION_POWER_SAVE_WHITELIST_CHANGED` to
registered receivers; AlarmManager exempts allowlisted app ids from the exact-alarm
permission (`isExemptFromExactAlarmPermissionNoLock`), and Settings hides their
"Alarms & reminders" switch. `DomainVerificationService` reports every web domain an app
declares (`DomainVerificationCollector.collectAllWebDomains`) as VERIFIED, SELECTED or NONE;
only a holder of `UPDATE_DOMAIN_VERIFICATION_USER_SELECTION` (Settings) changes the user
state, and selecting a domain removes it from other apps' selections. Resolution of a web
intent with several candidates (`CrossProfileIntentResolverEngine`
`.filterCandidatesWithDomainPreferredActivitiesLPrBody`) keeps only the approved apps for an
app link intent and otherwise only the browsers.

## Decision

1. **Two Control Center switches that are not app-ops.** `SpecialAccess` gains
   `settings:ignore_battery_optimizations` (shown for an app requesting
   REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, or already allowlisted so the user can undo it)
   and `settings:open_supported_links` (shown for an app declaring a web domain). They use
   the existing host-shell-only `special-access` command, rows, panel dialog and visit
   flow. As in Android 16, neither screen answers RESULT_OK: the app reads its state back
   when the details close.
2. **Battery optimization** (`PowerAllowlist`): on puts the installation on the user power
   allowlist. `DeviceIdleController` reports it through the membership checks, the user
   and full lists (filtered by the caller's package visibility, as AOSP's
   `filterAppAccess`) and the app id arrays; registered receivers hear
   `ACTION_POWER_SAVE_WHITELIST_CHANGED`; `ExactAlarmAccess.exempt` covers the member's app
   id. A PC applies no Doze, App Standby or background restriction, so the app's background
   work already runs; the switch changes what Android ties to the allowlist, nothing is
   reported that does not hold. Apps still cannot write the allowlist.
3. **Open supported links** (`LinkHandling`): on allows link handling and selects every
   declared web domain, revoking another app's selection of the same domain; off disallows
   link handling and clears the selections. `getDomainVerificationUserState` answers an
   installed APK's record (SELECTED or NONE; never VERIFIED: Gesher has no verification
   agent); built-in packages keep no record. App writes of the user state throw
   SecurityException, as for an app without UPDATE_DOMAIN_VERIFICATION_USER_SELECTION.
4. **Web link resolution follows Android 12+.** `PackageManagerService.query` applies
   `LinkHandling.filter` to a web intent without package or component that more than one
   activity answers: for an app link the approved app's activity (the most recently
   installed approved package, its last declared match), else only browsers (the Windows
   default browser, or installed ones; Gesher has no default browser role, so all of them);
   every candidate when nothing else remains. Other web intents keep the apps, then the
   browsers. `ApkPackage` and `BrowserPackageSupport` now fill `ResolveInfo`'s
   auto-resolution flag (BROWSABLE filters) and `handleAllWebDataURI`, as AOSP's
   `ComponentResolver` does.
5. **Storage.** Both choices are rows of `PackageChoiceStore`, bound to the installation's
   enabled-state owner: an update keeps them (links keep only still-declared domains), an
   uninstall retires the owner so a reinstall starts without them. Commits are atomic and
   synced; an unreadable file grants nothing. Standalone in-process services keep them in
   memory only.

## Consequences

- Aurora Store's "Background downloads" and "App links" can be granted and revoked from
  its own permission screen, and its auto-update and link handling follow the user.
- **Behavior change:** an http(s) link that another app starts no longer opens in an app
  merely because the app declares the domain; it opens in the browser until the user turns
  on that app's "Open supported links". This is Android's behavior on a device without a
  verification agent. Apps whose `autoVerify` links Android would verify through Digital
  Asset Links (`delegate_permission/common.handle_all_urls`) need the user's switch on
  Gesher. Verifying them (as AOSP's StatementService does) is left for later; it would
  fetch each declared domain's `assetlinks.json` after installation.
- `queryIntentActivityOptions` (`ActivityOptionsResolver`) does not apply the app link
  filter yet.
- Not changed by this decision (they need a maintainer scope decision): silent updates
  (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`, `ENFORCE_UPDATE_OWNERSHIP`: every installation
  still asks for consent on Windows) and installers' access to other packages'
  `Android/obb` directories.

## Verification

- `tools/test_package_choice_store.py`: the production store over real files (round trips,
  rejected and failed writes leave file and memory unchanged, damaged files grant nothing).
- `BackgroundAndLinksAccessTest` (tests/dex-services, track 94): real PM, SpecialAccess,
  DeviceIdleController, DomainVerificationService and resolution, read through Android's
  `PowerExemptionManager` and `DomainVerificationManager` over generated Binder parcels;
  exact-alarm exemption, refused app writes, stale package generations and persistence.
- `ControlPanelSpecialAccessChecks.ps1`: the panel's labels, row parsing and validation
  for the `settings:` switches.
- Not run by the author: the Windows/ART tracks (they need the CI build) and a manual
  check with Aurora Store on a Gesher device.
