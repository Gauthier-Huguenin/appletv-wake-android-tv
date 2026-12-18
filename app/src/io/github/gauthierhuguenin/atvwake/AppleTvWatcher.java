package io.github.gauthierhuguenin.atvwake;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.gauthierhuguenin.atvwake.companion.CompanionClient;

/**
 * Stays connected to the Apple TV and turns the TV on when the Apple TV leaves sleep.
 *
 * <p>tvOS sometimes stops pushing events on a connection that stays open (seen after the Apple TV
 * sleeps): nothing fails, the wake-up just never arrives. So the session is renewed every few minutes,
 * by an alarm that also fires while the TV is in standby.
 */
final class AppleTvWatcher implements Runnable {
    private static final int UNKNOWN = 0;
    private static final long REFRESH_MS = 5 * 60_000;
    /** A state older than this is not compared with the next one: the wake-up would be too old. */
    private static final long STATE_MAX_AGE_MS = 2 * REFRESH_MS;
    private static final String ACTION_REFRESH = "io.github.gauthierhuguenin.atvwake.REFRESH";

    private final Context context;
    private final PowerManager power;
    private final PowerManager.WakeLock cpu;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AlarmManager alarms;
    private final PendingIntent refreshIntent;
    private final BroadcastReceiver refreshReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            refresh();
        }
    };
    private volatile boolean refreshing;
    private volatile boolean running = true;
    private volatile CompanionClient client;
    private Thread thread;
    private String host;
    private int port;
    private int lastState = UNKNOWN;
    /** When lastState was last known to be current (elapsedRealtime). */
    private long lastStateTime;

    AppleTvWatcher(Context context) {
        this.context = context.getApplicationContext();
        power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        cpu = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AppleTVWake:watch");
        cpu.setReferenceCounted(false);
        alarms = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        refreshIntent = PendingIntent.getBroadcast(this.context, 0,
                new Intent(ACTION_REFRESH).setPackage(this.context.getPackageName()),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    void start() {
        context.registerReceiver(refreshReceiver, new IntentFilter(ACTION_REFRESH));
        scheduleRefresh();
        thread = new Thread(this, "AppleTvWatcher");
        thread.start();
    }

    void stop() {
        running = false;
        alarms.cancel(refreshIntent);
        try {
            context.unregisterReceiver(refreshReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        CompanionClient c = client;
        if (c != null) c.close();
        if (thread != null) thread.interrupt();
    }

    /** Exact alarm, allowed in Doze (the app is on the Doze whitelist, so the interval is not throttled). */
    private void scheduleRefresh() {
        alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + REFRESH_MS, refreshIntent);
    }

    /** Closes the current session; the loop reconnects at once. */
    private void refresh() {
        scheduleRefresh();
        cpu.acquire(60_000); // the CPU must stay up until the watcher thread has reconnected
        CompanionClient c = client;
        if (c != null && c.isStarted()) {
            refreshing = true;
            c.close();
        }
    }

    @Override
    public void run() {
        long backoff = 2_000;
        boolean announce = true;
        while (running) {
            // Keep the CPU awake while (re)connecting, even if the TV is in standby.
            cpu.acquire(60_000);
            refreshing = false;
            CompanionClient c = new CompanionClient();
            client = c;
            try {
                if (host == null) resolve();
                c.connect(host, port, 8_000);
                // Keep the previous state across reconnections, so that a wake-up that happened
                // while reconnecting is still seen as one; but not if it is too old.
                if (SystemClock.elapsedRealtime() - lastStateTime > STATE_MAX_AGE_MS) lastState = UNKNOWN;
                c.start(new CompanionClient.Credentials(Prefs.string(context, Prefs.CREDENTIALS)), Prefs.RP_ID,
                        this::onState);
                if (announce) Log.write(context, "connected to the Apple TV (" + host + ":" + port + ")");
                announce = false;
                backoff = 2_000;
                cpu.release();
                c.loop();
            } catch (Throwable e) {
                if (refreshing) {
                    refreshing = false;
                } else {
                    // Never crash the service: log and retry later.
                    if (running) Log.write(context, "Apple TV connection lost: " + e);
                    announce = true;
                    host = null; // the Companion port changes when the Apple TV restarts
                }
            } finally {
                client = null;
                c.close();
                cpu.release();
            }
            if (!running) break;
            if (!announce) continue; // planned refresh: reconnect at once
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                break;
            }
            backoff = Math.min(backoff * 2, 60_000);
        }
    }

    private void onState(int state) {
        cpu.acquire(10_000);
        boolean screenOn = power.isInteractive();
        lastStateTime = SystemClock.elapsedRealtime();
        if (state != lastState) {
            Log.write(context, "Apple TV state " + lastState + " -> " + state + ", TV " + (screenOn ? "on" : "in standby"));
        }
        // Only a real wake-up counts: asleep, then awake (possibly across a reconnection).
        if (lastState == CompanionClient.ASLEEP && state != CompanionClient.ASLEEP && !screenOn) {
            Log.write(context, "turning the TV on");
            main.post(() -> context.startActivity(new Intent(context, WakeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        }
        lastState = state;
    }

    /** Finds the Apple TV over Bonjour (its Companion port changes on every restart). */
    private void resolve() throws IOException {
        String name = Prefs.string(context, Prefs.APPLE_TV_NAME);
        NsdManager nsd = (NsdManager) context.getSystemService(Context.NSD_SERVICE);
        CountDownLatch done = new CountDownLatch(1);
        NsdManager.DiscoveryListener discovery = new NsdManager.DiscoveryListener() {
            @Override
            public void onServiceFound(NsdServiceInfo info) {
                if (!info.getServiceName().equals(name)) return;
                nsd.resolveService(info, new NsdManager.ResolveListener() {
                    @Override
                    public void onServiceResolved(NsdServiceInfo r) {
                        host = r.getHost().getHostAddress();
                        port = r.getPort();
                        done.countDown();
                    }

                    @Override
                    public void onResolveFailed(NsdServiceInfo r, int error) {
                        Log.write(context, "Bonjour resolve failed: " + error);
                    }
                });
            }

            @Override
            public void onServiceLost(NsdServiceInfo info) {}

            @Override
            public void onDiscoveryStarted(String type) {}

            @Override
            public void onDiscoveryStopped(String type) {}

            @Override
            public void onStartDiscoveryFailed(String type, int error) {
                done.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String type, int error) {}
        };
        nsd.discoverServices("_companion-link._tcp", NsdManager.PROTOCOL_DNS_SD, discovery);
        try {
            done.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try {
                nsd.stopServiceDiscovery(discovery);
            } catch (RuntimeException ignored) {
            }
        }
        if (host == null) throw new IOException("Apple TV \"" + name + "\" not found on the network");
    }
}
