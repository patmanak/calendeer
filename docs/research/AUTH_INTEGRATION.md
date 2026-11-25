# Proton authentication integration

The Android adapter uses Proton Core 36.8.0 with its maintained SRP and crypto
implementations. The matching source JARs are published under
[Maven Central](https://repo.maven.apache.org/maven2/me/proton/core/).
Contako adaptations and exact source records live in
[proton-auth provenance](../../proton-auth/PROVENANCE.md).

The Calendar-specific composition follows public Android Calendar sources at
commit `83bbd6a15b0aaa135e424fb5ac195c0a52929b4f` (release/2.34.0):

- [ApplicationModule](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/di/ApplicationModule.kt)
  selects `Product.Calendar`. Use that product consistently for auth, user and
  local account repositories; it also selects the Calendar challenge identity.
- [Build configuration](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/build.gradle.kts)
  and [constants](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/common/Constants.kt)
  select the `calendar-api` prefix and `proton.me` host. The adapter uses
  `https://calendar-api.proton.me/`.
- Core's login response supplies session scopes; the adapter preserves them
  through second factor and refresh instead of inventing requested scopes.

Authenticated identity is deliberately separate from Calendar readiness.
[BootstrapCalendarUseCase](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/domain/usecase/BootstrapCalendarUseCase.kt)
loads calendar keys, passphrases and membership. The subsequent
[passphrase cache use case](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/domain/usecase/CacheCalendarPassphraseUseCase.kt)
selects an address/member and verifies/decrypts the calendar passphrase. These
operations belong to the later calendar adapter, before enabling synchronization.

This login integration unlocks existing account keys. It does not import account
setup, recovery, password changes or automatic calendar/background worker startup.
Protocol changes remain inside the adapter module.

## Third-party application identity

The Proton Drive SDK guidance, reviewed on 2026-11-25, requires third-party
clients to identify the actual application and build in `x-pm-appversion` and
to use Proton's official Drive endpoints. Drive documents the pattern
`external-drive-{name}@{semver}-{channel}+{suffix}`, with optional release
channel and build metadata. Its CLI documentation reserves `cli-drive` for
Proton releases and documents a separate convention for repackaging. [Drive SDK
guidance](https://github.com/ProtonDriveApps/sdk#usage-guidelines-for-personal-projects) ·
[Drive CLI identification](https://github.com/ProtonDriveApps/sdk/tree/main/cli#application-identification-x-pm-appversion)

The public Android and web Calendar sources reviewed show Proton's own client
configuration. The review found no published Calendar equivalent of Drive's
third-party header convention or registration process. [Android Calendar
configuration](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/di/ApplicationModule.kt) ·
[Web client configuration](https://github.com/ProtonMail/WebClients/blob/main/packages/shared/lib/constants.ts)

Calendeer calls `calendar-api.proton.me` with `Other_<version>+andcalendarbridge`
as its `x-pm-appversion` and `CalendarBridge/<version> (Android)` as its user
agent. Both headers use the installed APK's `versionName`. They take up to
three leading numeric components, pad abbreviated versions with zeros and
omit suffixes such as `-dev`, `-rc1` and build metadata. For example, the
`0.1.0-dev` APK still reports `Other_0.1.0+andcalendarbridge`. The validator
expects the exact header generated for the installed APK.

Host tests check both headers on a Proton Core request to a local server.
On the test phone, a debug APK with `versionName=0.1.1-rc1` loaded the live
Calendar catalogue using the retained test session. The earlier `0.1.0`
catalogue check is part of the [baseline validation](../VALIDATION.md).
