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
- Calendar Bridge uses its own `Other_0.1.0+andcalendarbridge` client header and
  user agent, with an exact validator adapted from Contako. It does not copy the
  official app identity. Source inspection and local validation cannot establish
  that Proton accepts this client identity; that requires live qualification.

Authenticated identity is deliberately separate from Calendar readiness.
[BootstrapCalendarUseCase](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/domain/usecase/BootstrapCalendarUseCase.kt)
loads calendar keys, passphrases and membership. The subsequent
[passphrase cache use case](https://github.com/ProtonMail/android-calendar/blob/83bbd6a15b0aaa135e424fb5ac195c0a52929b4f/app/src/main/java/me/proton/android/calendar/domain/usecase/CacheCalendarPassphraseUseCase.kt)
selects an address/member and verifies/decrypts the calendar passphrase. These
operations belong to the later calendar adapter, before enabling synchronization.

This login integration unlocks existing account keys. It does not import account
setup, recovery, password changes or automatic calendar/background worker startup.
Protocol changes remain inside the adapter module.

## Proton Drive SDK comparison

Proton's Drive integration guidance calls for an honest version header,
official service endpoints, and clear third-party disclosure where credentials
are entered. The developer guide describes Drive's own header format and the
SDK's authentication boundary. The format is specific to Drive. [Drive SDK
integration guidance](https://github.com/ProtonDriveApps/sdk#usage-guidelines-for-personal-projects)

The Drive CLI delegates sign-in to the browser and stores the session in the OS
secret store. Its account client is wired separately from the Drive SDK. For
third-party builds of the CLI, the account client uses Drive's external client
identifier. A browser-based Calendar equivalent would need evidence of a
Calendar client identity and of the granted Calendar and Mail scopes.
[CLI authentication](https://github.com/ProtonDriveApps/sdk/tree/main/cli#authentication) ·
[Account composition](https://github.com/ProtonDriveApps/sdk/blob/main/cli/src/api/index.ts) ·
[Drive CLI client identity](https://github.com/ProtonDriveApps/sdk/blob/main/cli/src/config.ts)

Calendeer already uses its own client identity, Proton Core for SRP and TOTP,
and Android Keystore-backed local protection. The next improvements are a
third-party disclosure at sign-in and an app-version header derived from the
installed build. Changing the header requires a fresh sign-in and a retained
session check against Calendar. A refresh regression test should cover a stale
session snapshot arriving after token rotation. The existing lease check
compares logout and generation state. The refresh also needs to recognize
an already rotated token pair.
