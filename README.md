# Capacitor Android: unsynchronized cross-thread state

Two reproductions, each a JVM unit test in a stock Capacitor 8.6.0 app (`npm init` +
`npx cap add android`). No device or emulator is needed.

| Test | State | Issue |
|---|---|---|
| [`SavedCallsRaceTest`](android/app/src/test/java/com/getcapacitor/SavedCallsRaceTest.java) | `Bridge.savedCalls`, `Bridge.savedPermissionCallIds` | https://github.com/ionic-team/capacitor/issues/8727 |
| [`ListenerTableRaceTest`](android/app/src/test/java/com/getcapacitor/ListenerTableRaceTest.java) | `Plugin.eventListeners`, `Plugin.retainedEventArguments` | https://github.com/ionic-team/capacitor/issues/8786 |

Changes to the generated project: the two test files, and in `android/app/build.gradle`
test logging, `unitTests.returnDefaultValues` (Capacitor's `Logger` calls
`android.util.Log`) and a test dependency on `org.json` (for `JSObject`; the `android.jar`
one is a stub in local unit tests).

## Run

Requirements: Node/npm, JDK 21 (the version tested; Gradle 8.14.3, which the generated
wrapper pins, failed on JDK 25 in another project on the same host), and the Android SDK
(`ANDROID_HOME`, or `sdk.dir` in `android/local.properties`).

```sh
npm install
npm test                 # both tests (each runs `cap sync android` first)
npm run test:savedcalls  # SavedCallsRaceTest only
npm run test:listeners   # ListenerTableRaceTest only

npm run fix:apply        # applies PR #8776 to node_modules/@capacitor/android
npm run test:savedcalls  # passes
npm run fix:revert
```

The test scripts turn off the Gradle build cache. Otherwise a cached result from an earlier
run can be restored and the test does not run.

Both tests run their threads back to back with no other work between the calls, so they
reach these interleavings much more often than an app does. They show that the
interleavings break the data structures. They do not measure how often that happens on a
device.

Results below: Linux x86_64, 16 cores, JDK 21.

## 1. `Bridge.savedCalls` / `savedPermissionCallIds` (#8727)

`SavedCallsRaceTest` calls the real `Bridge` methods on two threads, in the pattern
Capacitor itself uses:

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

`patches/pr-8776.diff` is the output of `gh pr diff 8776` at the PR's head commit
`4e2cf7027a1a2161eb2712c35158f96b2a505f1f`. It applies to 8.6.0 with line offsets.

Results:

- Capacitor 8.6.0, eight runs: 200/200 rounds failed in every run. Per run, lostListeners
  20-42, lostPermissionCalls 147k-216k (of 500k), staleEntries 155k-222k.
- With PR #8776 applied, five runs: 0 failed rounds, all counters 0.

## 2. `Plugin.eventListeners` / `retainedEventArguments` (#8786)

Each plugin keeps its listeners in `eventListeners` (`HashMap<String, List<PluginCall>>`,
the lists are `ArrayList`s) and events fired before the first listener in
`retainedEventArguments` (`HashMap<String, List<JSObject>>`), with no lock. In an app:

| Thread | Access |
|---|---|
| `CapacitorPlugins` handler thread | `addListener` (map put, list add; the first listener of an event also takes and delivers the retained events), `removeListener` (list remove) |
| main thread | `Bridge.reset()` on page load -> `removeAllListeners()` -> `eventListeners.clear()` |
| the thread the plugin calls `notifyListeners` from | reads the map and copies the list (`new CopyOnWriteArrayList(listeners)`); with no listener and `retainUntilConsumed`, appends to `retainedEventArguments`. For `@capacitor/app` this is the main thread; for a plugin forwarding events from a native callback, that callback's thread |

`ListenerTableRaceTest` uses a plain `Plugin` (its constructor sets up both maps; no
bridge is needed except `removeListener`'s `getSavedCall`, for which the test reuses the
constructor-less `Bridge` of test 1, touched by one thread only). Listener calls are
`PluginCall` subclasses that record what they receive instead of sending it to a WebView.
Two scenarios, each run on the stock `Plugin` and on `LockedPlugin`, a subclass that runs
`addListener`, `removeListener`, `removeAllListeners`, `notifyListeners` and
`hasListeners` under one re-entrant lock:

- **notifyWhileListenersChange** (200 rounds): the `CapacitorPlugins` thread adds 2000
  listeners and removes every second one while a `notifier` thread calls
  `notifyListeners` in a loop. Checks that `notifyListeners` never throws and that 1000
  listeners remain.
- **retainedEventsReachFirstListener** (20000 rounds): the `notifier` thread fires 40
  numbered events with `retainUntilConsumed = true`; the `CapacitorPlugins` thread adds
  the first listener after a random number of them. Each event must reach the listener
  exactly once, directly or as a retained event.

Results, stock `Plugin`, four runs:

| Scenario | Failed rounds per run | What failed |
|---|---|---|
| notifyWhileListenersChange | 154-196 of 200 | `NullPointerException` in `notifyListeners` (`call` is `null` in the list copy; probably the copy read the `ArrayList` while `add` or `remove` changed it), 528-2948 per run |
| retainedEventsReachFirstListener | 340-877 of 20000 | events never delivered (4290-8552 per run), and `ConcurrentModificationException` thrown by `addListener` on the `CapacitorPlugins` thread (164-313 per run) |

`LockedPlugin`: 0 failed rounds in every run of both scenarios (three runs of the first
scenario, four of the second).

What these would do in an app, from reading the 8.6.0 sources (not observed in an app):

- The `NullPointerException` is thrown to the caller of `notifyListeners`; for
  `@capacitor/app` that is the main thread.
- An exception in `addListener` is caught by the runnable in `Bridge.callPluginMethod` and
  rethrown as a `RuntimeException` on the `CapacitorPlugins` handler thread; Capacitor does
  not catch it there.
- A lost event is either appended to a retained list that `addListener` has already taken
  and delivered, or left in `retainedEventArguments` for a later "first listener"; the
  listener that was just added does not get it.
