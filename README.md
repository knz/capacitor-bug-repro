# Reproduction: ionic-team/capacitor#8727

Android `Bridge.savedCalls` and `Bridge.savedPermissionCallIds` are a `HashMap` and a
`HashMap` of `LinkedList`s, read and written from more than one thread without a lock.
Issue: https://github.com/ionic-team/capacitor/issues/8727

This is a stock Capacitor 8.6.0 app (`npm init` + `npx cap add android`, unchanged
except for test logging in `android/app/build.gradle`) with one JVM unit test,
[`android/app/src/test/java/com/getcapacitor/SavedCallsRaceTest.java`](android/app/src/test/java/com/getcapacitor/SavedCallsRaceTest.java).
No device or emulator is needed.

## What the test does

It calls the real `Bridge` methods from `@capacitor/android` 8.6.0 on two threads, in the
pattern Capacitor itself uses:

| Test thread | Stands for | Bridge calls |
|---|---|---|
| `CapacitorPlugins` | the plugin handler thread (`taskHandler`) | `saveCall` for a kept-alive listener call (what `callPluginMethod` does after `addListener`), and every second iteration `savePermissionCall` (what `Plugin.requestPermissionForAliases` does), then hands a "permission result" to the main thread |
| `main` | the main thread, where AndroidX delivers `ActivityResultCallback`s | `getPermissionCall` (as `Plugin.triggerPermissionCallback`), then `releaseCall` (as `PluginCall.resolve` -> `MessageHandler.sendResponseMessage`) |

The hand-off between the two threads goes through a `LinkedBlockingQueue`, which, like
posting to the main `Looper`, orders everything the plugin thread did before the hand-off
ahead of the main thread's handling of it. The races left are the ones between the
plugin thread's later saves and the main thread's polls and removes.

`Bridge`'s constructor needs an `Activity` and a `WebView`, which the saved-call methods
do not use. The test allocates a `Bridge` without running its constructor and sets the
two maps as their field initialisers would. These are the only fields the methods under
test read.

After both threads finish, each round checks:

- **lostListeners:** listener calls that `getSavedCall` no longer finds. In an app, a
  later `removeListener` then does nothing and the listener stays registered.
- **lostPermissionCalls:** permission results for which `getPermissionCall` returned
  `null`. In an app, the `requestPermissions` promise never settles.
- **staleEntries:** the difference between the size of `savedCalls` and the number of
  listener calls it should hold, for example released calls that are still there.

200 rounds of 5000 listener calls and 2500 permission calls each.

## Run

Requirements: Node/npm, JDK 21 (the version tested; Gradle 8.14.3, which the generated
wrapper pins, failed on JDK 25 in another project on the same host), and the Android SDK
(`ANDROID_HOME`, or `sdk.dir` in `android/local.properties`).

```sh
npm install
npm test                 # runs `cap sync android`, then the test. Capacitor 8.6.0 as published: fails

npm run fix:apply        # applies PR #8776 to node_modules/@capacitor/android
npm test                 # passes
npm run fix:revert
```

`patches/pr-8776.diff` is the output of `gh pr diff 8776` at the PR's head commit
`4e2cf7027a1a2161eb2712c35158f96b2a505f1f`. It applies to 8.6.0 with line offsets.
`npm test` turns off the Gradle build cache. Otherwise a cached result from the other
variant can be restored and the test does not run.

## Results observed (Linux x86_64, 16 cores, JDK 21)

Capacitor 8.6.0, five runs: every round failed in every run (200/200 per run).

| Run | lostListeners | lostPermissionCalls | staleEntries |
|---|---|---|---|
| 1 | 39 | 155489 | 164855 |
| 2 | 25 | 147106 | 155510 |
| 3 | 20 | 175094 | 184511 |
| 4 | 31 | 213429 | 220991 |
| 5 | 42 | 196434 | 201942 |

With PR #8776 applied, four runs: 0 failed rounds, all counters 0.

The test runs the two threads back to back with no other work between the calls, so it
reaches these interleavings much more often than an app does. It shows that the
interleavings break the data structures. It does not measure how often they happen on
a device.
