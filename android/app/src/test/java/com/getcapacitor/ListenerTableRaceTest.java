package com.getcapacitor;

import static org.junit.Assert.assertEquals;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.Test;

/**
 * Reproduction for https://github.com/ionic-team/capacitor/issues/8786: the per-plugin
 * listener table race (Plugin.eventListeners and
 * Plugin.retainedEventArguments are HashMaps of ArrayLists with no lock).
 *
 * Threads, as in a running app:
 * - "CapacitorPlugins" (the plugin handler thread): Plugin.addListener / removeListener, which the
 *   page's addListener() / handle.remove() reach through Bridge.callPluginMethod.
 * - "notifier": the thread a plugin calls notifyListeners from. For @capacitor/app that is the
 *   main thread; for a plugin forwarding events from a native callback, that callback's thread.
 *
 * Scenarios, each run on the stock Plugin and on LockedPlugin (the same entry points under one
 * re-entrant lock, a candidate fix):
 * - notifyWhileListenersChange: listeners are added and removed while events are notified.
 *   Checks that notifyListeners never throws and that the listener list ends with exactly the
 *   listeners that were added and not removed.
 * - retainedEventsReachFirstListener: events are notified with retainUntilConsumed=true while
 *   the first listener is added. Each event must reach that listener exactly once, either
 *   directly or as a retained event delivered by addListener.
 */
public class ListenerTableRaceTest {

    private static final String EVENT = "tick";

    // Scenario 1
    private static final int ROUNDS_1 = 200;
    private static final int LISTENERS_PER_ROUND = 2000;

    // Scenario 2
    private static final int ROUNDS_2 = 20000;
    private static final int EVENTS_PER_ROUND = 40;

    /** The candidate fix: every listener-table entry point under one re-entrant lock. */
    public static class LockedPlugin extends Plugin {

        private final Object lock = new Object();

        @Override
        public void addListener(PluginCall call) {
            synchronized (lock) {
                super.addListener(call);
            }
        }

        @Override
        public void removeListener(PluginCall call) {
            synchronized (lock) {
                super.removeListener(call);
            }
        }

        @Override
        public void removeAllListeners() {
            synchronized (lock) {
                super.removeAllListeners();
            }
        }

        @Override
        protected void notifyListeners(String eventName, JSObject data, boolean retainUntilConsumed) {
            synchronized (lock) {
                super.notifyListeners(eventName, data, retainUntilConsumed);
            }
        }

        @Override
        protected boolean hasListeners(String eventName) {
            synchronized (lock) {
                return super.hasListeners(eventName);
            }
        }
    }

    /**
     * A listener call that records the events it receives instead of sending them to a WebView.
     * Scenario 1 delivers millions of events, so there it only counts them.
     */
    private static class Listener extends PluginCall {

        final Queue<Integer> received = new ConcurrentLinkedQueue<>();
        final AtomicInteger count = new AtomicInteger();
        private final boolean record;

        Listener(String callbackId, boolean record) {
            super(null, "Race", callbackId, "addListener", new JSObject().put("eventName", EVENT));
            this.record = record;
        }

        @Override
        public void resolve(JSObject data) {
            count.incrementAndGet();
            if (record) received.add(data.optInt("seq", -1));
        }
    }

    @Test
    public void stockPlugin_notifyWhileListenersChange() throws Exception {
        notifyWhileListenersChange(Plugin::new);
    }

    @Test
    public void lockedPlugin_notifyWhileListenersChange() throws Exception {
        notifyWhileListenersChange(LockedPlugin::new);
    }

    @Test
    public void stockPlugin_retainedEventsReachFirstListener() throws Exception {
        retainedEventsReachFirstListener(Plugin::new);
    }

    @Test
    public void lockedPlugin_retainedEventsReachFirstListener() throws Exception {
        retainedEventsReachFirstListener(LockedPlugin::new);
    }

    private void notifyWhileListenersChange(Supplier<Plugin> newPlugin) throws Exception {
        int failedRounds = 0;
        int notifyExceptions = 0;
        int pluginThreadExceptions = 0;
        int wrongListenerCount = 0;
        String firstException = null;

        for (int round = 0; round < ROUNDS_1; round++) {
            Plugin plugin = newPlugin.get();
            Bridge bridge = SavedCallsRaceTest.newBridgeWithoutWebView();
            plugin.bridge = bridge;
            AtomicBoolean done = new AtomicBoolean(false);
            AtomicInteger notifyErrors = new AtomicInteger();
            Throwable[] pluginError = new Throwable[1];
            String[] firstError = new String[1];
            CountDownLatch start = new CountDownLatch(1);
            int finalRound = round;

            Thread pluginThread = new Thread(() -> {
                try {
                    start.await();
                    Listener previous = null;
                    for (int i = 0; i < LISTENERS_PER_ROUND; i++) {
                        Listener listener = new Listener("L" + finalRound + "-" + i, false);
                        plugin.addListener(listener);
                        bridge.saveCall(listener); // what callPluginMethod does after addListener
                        if (previous != null) {
                            // what the page's handle.remove() sends for the previous listener
                            JSObject args = new JSObject().put("eventName", EVENT).put("callbackId", previous.getCallbackId());
                            plugin.removeListener(new PluginCall(null, "Race", "R" + i, "removeListener", args));
                            previous = null;
                        } else {
                            previous = listener;
                        }
                    }
                } catch (Throwable t) {
                    pluginError[0] = t;
                } finally {
                    done.set(true);
                }
            }, "CapacitorPlugins");

            Thread notifier = new Thread(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    return;
                }
                int seq = 0;
                while (!done.get()) {
                    try {
                        plugin.notifyListeners(EVENT, new JSObject().put("seq", seq++), false);
                    } catch (Throwable t) {
                        notifyErrors.incrementAndGet();
                        if (firstError[0] == null) firstError[0] = "[notifier] " + t;
                    }
                }
            }, "notifier");

            pluginThread.start();
            notifier.start();
            start.countDown();
            pluginThread.join();
            notifier.join();

            int expected = LISTENERS_PER_ROUND / 2;
            int actual = listenerCount(plugin);
            boolean failed = false;
            if (notifyErrors.get() > 0) {
                notifyExceptions += notifyErrors.get();
                failed = true;
                if (firstException == null) firstException = firstError[0];
            }
            if (pluginError[0] != null) {
                pluginThreadExceptions++;
                failed = true;
                if (firstException == null) firstException = "[CapacitorPlugins] " + pluginError[0];
            }
            if (actual != expected) {
                wrongListenerCount++;
                failed = true;
            }
            if (failed) failedRounds++;
        }

        String summary = String.format(
            "%s notifyWhileListenersChange: rounds=%d failedRounds=%d notifyExceptions=%d " +
            "pluginThreadExceptions=%d wrongListenerCount=%d firstException=%s",
            name(newPlugin), ROUNDS_1, failedRounds, notifyExceptions, pluginThreadExceptions, wrongListenerCount, firstException
        );
        System.out.println("ListenerTableRaceTest: " + summary);
        assertEquals(summary, 0, failedRounds);
    }

    private void retainedEventsReachFirstListener(Supplier<Plugin> newPlugin) throws Exception {
        int failedRounds = 0;
        int lostEvents = 0;
        int duplicatedEvents = 0;
        int exceptions = 0;
        String firstException = null;

        for (int round = 0; round < ROUNDS_2; round++) {
            Plugin plugin = newPlugin.get();
            Listener listener = new Listener("L" + round, true);
            AtomicInteger sent = new AtomicInteger();
            int addAfter = ThreadLocalRandom.current().nextInt(EVENTS_PER_ROUND);
            Throwable[] errors = new Throwable[2];
            CountDownLatch start = new CountDownLatch(1);

            Thread pluginThread = new Thread(() -> {
                try {
                    start.await();
                    while (sent.get() < addAfter) Thread.onSpinWait();
                    plugin.addListener(listener);
                } catch (Throwable t) {
                    errors[0] = t;
                }
            }, "CapacitorPlugins");

            Thread notifier = new Thread(() -> {
                try {
                    start.await();
                    for (int seq = 0; seq < EVENTS_PER_ROUND; seq++) {
                        plugin.notifyListeners(EVENT, new JSObject().put("seq", seq), true);
                        sent.incrementAndGet();
                    }
                } catch (Throwable t) {
                    errors[1] = t;
                }
            }, "notifier");

            pluginThread.start();
            notifier.start();
            start.countDown();
            pluginThread.join();
            notifier.join();

            int[] counts = new int[EVENTS_PER_ROUND];
            for (int seq : listener.received) {
                if (seq >= 0 && seq < EVENTS_PER_ROUND) counts[seq]++;
            }
            int lost = 0;
            int duplicated = 0;
            for (int c : counts) {
                if (c == 0) lost++;
                if (c > 1) duplicated += c - 1;
            }
            int errorCount = 0;
            for (int i = 0; i < errors.length; i++) {
                if (errors[i] != null) {
                    errorCount++;
                    if (firstException == null) {
                        firstException = (i == 0 ? "[CapacitorPlugins] " : "[notifier] ") + errors[i];
                    }
                }
            }
            lostEvents += lost;
            duplicatedEvents += duplicated;
            exceptions += errorCount;
            if (lost + duplicated + errorCount > 0) failedRounds++;
        }

        String summary = String.format(
            "%s retainedEventsReachFirstListener: rounds=%d failedRounds=%d lostEvents=%d " +
            "duplicatedEvents=%d exceptions=%d firstException=%s",
            name(newPlugin), ROUNDS_2, failedRounds, lostEvents, duplicatedEvents, exceptions, firstException
        );
        System.out.println("ListenerTableRaceTest: " + summary);
        assertEquals(summary, 0, failedRounds);
    }

    private static String name(Supplier<Plugin> newPlugin) {
        return newPlugin.get() instanceof LockedPlugin ? "LockedPlugin" : "Plugin";
    }

    @SuppressWarnings("unchecked")
    private static int listenerCount(Plugin plugin) throws Exception {
        Field f = Plugin.class.getDeclaredField("eventListeners");
        f.setAccessible(true);
        List<PluginCall> listeners = ((Map<String, List<PluginCall>>) f.get(plugin)).get(EVENT);
        return listeners == null ? 0 : listeners.size();
    }
}
