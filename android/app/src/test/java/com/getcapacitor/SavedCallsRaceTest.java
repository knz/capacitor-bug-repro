package com.getcapacitor;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.Test;

/**
 * Reproduction for https://github.com/ionic-team/capacitor/issues/8727
 *
 * Drives the real Bridge.saveCall / savePermissionCall / getPermissionCall / releaseCall /
 * getSavedCall from two threads, in the same pattern Capacitor uses at runtime:
 *
 * - "plugin" thread (stands for the CapacitorPlugins handler thread): for each iteration,
 *   saves a kept-alive listener call (what callPluginMethod does after addListener), and
 *   every few iterations saves a permission call (what Plugin.requestPermissionForAliases
 *   does) and hands a "permission result" to the main thread (what the AndroidX
 *   ActivityResultLauncher does by posting to the main looper).
 * - "main" thread: for each permission result, runs getPermissionCall (as
 *   Plugin.triggerPermissionCallback does) and releases the call (as PluginCall.resolve ->
 *   MessageHandler.sendResponseMessage -> Bridge.releaseCall does).
 *
 * After both threads finish, with correct synchronization:
 * - every listener call is still retrievable with getSavedCall (otherwise a later
 *   removeListener would find nothing and leave the listener registered),
 * - every permission result found its saved call (otherwise the JS promise never settles),
 * - savedCalls holds exactly the listener calls (no stale permission calls).
 */
public class SavedCallsRaceTest {

    private static final int ROUNDS = 200;
    private static final int LISTENERS_PER_ROUND = 5000;
    private static final int PERMISSION_EVERY = 2;
    private static final String PLUGIN_ID = "Race";
    private static final String DONE = "__done__";

    @Test
    public void savedCallsSurviveConcurrentPluginAndMainThreadAccess() throws Exception {
        int lostListeners = 0;
        int lostPermissionCalls = 0;
        int staleEntries = 0;
        int crashes = 0;
        int failedRounds = 0;

        for (int round = 0; round < ROUNDS; round++) {
            int[] r = runRound(round);
            lostListeners += r[0];
            lostPermissionCalls += r[1];
            staleEntries += r[2];
            crashes += r[3];
            if (r[0] + r[1] + r[2] + r[3] > 0) failedRounds++;
        }

        String summary = String.format(
            "rounds=%d failedRounds=%d lostListeners=%d lostPermissionCalls=%d staleEntries=%d crashes=%d",
            ROUNDS, failedRounds, lostListeners, lostPermissionCalls, staleEntries, crashes
        );
        System.out.println("SavedCallsRaceTest: " + summary);
        assertEquals(summary, 0, failedRounds);
    }

    /** Returns {lostListeners, lostPermissionCalls, staleEntries, crashes}. */
    private int[] runRound(int round) throws Exception {
        Bridge bridge = newBridgeWithoutWebView();
        BlockingQueue<String> permissionResults = new LinkedBlockingQueue<>();
        List<PluginCall> listeners = new ArrayList<>();
        CountDownLatch start = new CountDownLatch(1);
        Throwable[] failure = new Throwable[2];
        int[] lostPermissionCalls = { 0 };

        Thread plugin = new Thread(() -> {
            try {
                start.await();
                for (int i = 0; i < LISTENERS_PER_ROUND; i++) {
                    PluginCall listener = call("L" + round + "-" + i);
                    listeners.add(listener);
                    bridge.saveCall(listener);
                    if (i % PERMISSION_EVERY == 0) {
                        bridge.savePermissionCall(call("P" + round + "-" + i));
                        permissionResults.add("result");
                    }
                }
            } catch (Throwable t) {
                failure[0] = t;
            } finally {
                permissionResults.add(DONE);
            }
        }, "CapacitorPlugins");

        Thread main = new Thread(() -> {
            try {
                start.await();
                while (!DONE.equals(permissionResults.take())) {
                    PluginCall saved = bridge.getPermissionCall(PLUGIN_ID);
                    if (saved == null) {
                        lostPermissionCalls[0]++;
                    } else {
                        bridge.releaseCall(saved);
                    }
                }
            } catch (Throwable t) {
                failure[1] = t;
            }
        }, "main");

        plugin.start();
        main.start();
        start.countDown();
        plugin.join();
        main.join();

        int crashes = 0;
        for (Throwable t : failure) {
            if (t != null) {
                crashes++;
                System.out.println("round " + round + ": " + t);
            }
        }
        int lostListeners = 0;
        for (PluginCall listener : listeners) {
            if (bridge.getSavedCall(listener.getCallbackId()) == null) lostListeners++;
        }
        int stale = savedCallsSize(bridge) - (listeners.size() - lostListeners);
        return new int[] { lostListeners, lostPermissionCalls[0], Math.abs(stale), crashes };
    }

    private static PluginCall call(String callbackId) {
        return new PluginCall(null, PLUGIN_ID, callbackId, "method", null);
    }

    /**
     * Bridge's constructor needs an Activity and a WebView. The maps under test do not, so the
     * instance is allocated without running the constructor (sun.misc.Unsafe, via reflection)
     * and the fields used by the saved-call methods are initialised as their field
     * initialisers would. savedCallsLock exists only with the candidate fix (PR 8776).
     */
    private static Bridge newBridgeWithoutWebView() throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        Object unsafe = theUnsafe.get(null);
        Method allocate = unsafeClass.getMethod("allocateInstance", Class.class);
        Method fieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
        Method putObject = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);

        Bridge bridge = (Bridge) allocate.invoke(unsafe, Bridge.class);
        for (Field f : Bridge.class.getDeclaredFields()) {
            Object value;
            switch (f.getName()) {
                case "savedCalls":
                case "savedPermissionCallIds":
                    value = new HashMap<>();
                    break;
                case "savedCallsLock":
                    value = new Object();
                    break;
                default:
                    continue;
            }
            putObject.invoke(unsafe, bridge, fieldOffset.invoke(unsafe, f), value);
        }
        return bridge;
    }

    private static int savedCallsSize(Bridge bridge) throws Exception {
        Field f = Bridge.class.getDeclaredField("savedCalls");
        f.setAccessible(true);
        return ((java.util.Map<?, ?>) f.get(bridge)).size();
    }
}
