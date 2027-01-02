# ADR-0052: Offer an optional app lock that covers the screens, with platform APIs only

- **Status**: Accepted (2026-12-28)
- **Date**: 2026-12-28
- **Tags**: security, ui

## Context

NOVA can stop an array or a VM. Somebody who is handed the unlocked phone, or picks it up, can do that too. Issue #323 asks for an optional lock with biometrics or the phone's own PIN. It must work without Google services, on Android 8 (minSdk 26) and later.

## Decision

**A switch in Settings, off by default, locks the whole app. It protects the screens and nothing else.**

1. **What it is not.** It encrypts nothing. The API key is encrypted with the Android Keystore with or without it (ADR-0024). Background checks and their notifications go on (ADR-0048), and Android's own lock screen settings decide what those show. Whoever knows the phone's PIN, or has a fingerprint enrolled on it, can open NOVA. Settings says so in short.
2. **When.** At every start (a new process, or the activity opened anew) and when NOVA comes back after 60 seconds or more in the background. The time comes from the boot clock, so changing the phone's clock does not help. A device rotation or a permission dialog is not "the background"; a visit to the browser is.
3. **Nothing is composed while locked.** `LockableView` disposes the app's composition in `onStart`, before the next frame, and with it every dialog and sheet, which are windows of their own. A cover drawn on top would leave them, and the accessibility tree, in place. Until the setting has been read, nothing is shown either.

   For those windows `onStart` can be too late. On the way back they can draw before it, unlike the activity's own window, and one that has drawn stays on screen until the opening animation ends, even if it is removed at once: an API key was readable for a quarter of a second. So with the lock on they are made invisible in `onStop`, and visible again in `onStart` if NOVA is not locked. `WindowInspector` lists them, from Android 10 on. Android 8 and 9 have no public way to find them, so nothing is done there. Measured in the emulator: on Android 15 a dialog drew before `onStart` in 14 of 15 returns, on Android 8 and 9 in none of 37 each, also under load.
4. **What survives the lock.** View models, the open screen, scroll positions and an open server form with its typed text. An open confirmation ("Stop the array?"), a detail sheet or the notifications sheet closes: a command should not wait behind a lock. Back within the 60 seconds, everything is as it was.
5. **Tapped alerts.** The activity holds the request until the app's content is composed. Before that no server is switched. It is part of the saved state.
6. **Recent apps and screenshots.** `FLAG_SECURE` on all versions, only while the switch is on. Dialogs inherit it. `setRecentsScreenshotEnabled` (Android 13) covers only the recent apps.
7. **Authentication**, also needed to turn the switch on or off:

   | Android | What asks |
   |---|---|
   | 11 and later (API 30+) | `BiometricPrompt` with `BIOMETRIC_WEAK or DEVICE_CREDENTIAL` |
   | 9 and 10 (API 28-29) | `BiometricPrompt`, with a "Use screen lock" button that opens the system's PIN screen. A missing, empty or locked-out sensor opens it too |
   | 8 (API 26-27) | the system's PIN screen (`createConfirmDeviceCredentialIntent`) |

   Android 10 has a flag for the PIN (`setDeviceCredentialAllowed`). It is not used, so that 9 and 10 behave the same. A cancelled attempt leaves the lock screen with its button; the prompt does not come back by itself until the user leaves and returns.
8. **No screen lock on the phone.** The switch is unavailable and says why. **If the screen lock is removed later, NOVA stays locked**, explains it and links to Android's security settings; after a new screen lock is set, it opens as usual. Opening by itself would make "remove the PIN" the way around the lock.

## Consequences

- **Positive.** No new dependency, no Google services. One new install-time permission, `USE_BIOMETRIC`, which Android grants without asking.
- **Negative / trade-offs.** The lock is as strong as the phone's own. After the screen lock was removed, whoever holds the phone can set a new one and open NOVA with it; removing it needed the old one. An owner who does not want a screen lock any more has to set one once to turn the app lock off, or clear NOVA's data. While the lock is on the owner cannot take screenshots either. On Android 8 NOVA offers no fingerprint of its own; the system's screen may.
- **Trigger to revisit.** A device where the platform prompt misbehaves (`androidx.biometric` carries workarounds for some) or a dialog shows on return on Android 8 or 9, or a request for another delay.

## Alternatives considered

- **`androidx.biometric`.** It needs no Google services and hides the API differences, but it wants a `FragmentActivity` and a new dependency for three short code paths.
- **A separate lock activity on top.** The main activity would still start and could draw a frame below it, and its composition would stay alive.
- **Hiding the content behind an overlay.** Dialogs and sheets are separate windows and would stay visible.
- **Turning the lock off when the screen lock is removed**, silently or with a button. Friendlier, but then the lock is gone for whoever removed it.
- **Binding the API key to the authentication.** That would be real protection of the key, but the background checks could then not run, and a changed fingerprint would destroy the key.

## References

- Issue hellwand/nova#323; ADR-0024 (key storage), ADR-0048 (background checks and alert taps), #376 and #383 (what an alert tap must reach).

## Addendum (2027-01-02) — Home screen widget (#322)

Turning on the app lock clears widget readings, hides server names and disables refresh and server shortcuts. This also applies after authentication inside NOVA because the home screen remains visible outside the app. A pending result cannot restore a reading. Turning the lock off requires a fresh check. Scheduled alert checks and their notifications continue as before (ADR-0048).
