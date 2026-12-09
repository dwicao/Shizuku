package rikka.shizuku.server;

import static android.app.ActivityManagerHidden.UID_OBSERVER_ACTIVE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_CACHED;
import static android.app.ActivityManagerHidden.UID_OBSERVER_GONE;
import static android.app.ActivityManagerHidden.UID_OBSERVER_IDLE;

import android.app.ActivityManagerHidden;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.RemoteException;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.text.TextUtils;

import androidx.annotation.RequiresApi;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import kotlin.collections.ArraysKt;
import rikka.hidden.compat.ActivityManagerApis;
import rikka.hidden.compat.PackageManagerApis;
import rikka.shizuku.server.util.Android17Compat;
import rikka.hidden.compat.adapter.ProcessObserverAdapter;
import rikka.hidden.compat.adapter.UidObserverAdapter;
import rikka.shizuku.server.util.Logger;

public class BinderSender {

    private static final Logger LOGGER = new Logger("BinderSender");

    private static final String PERMISSION_MANAGER = "moe.shizuku.manager.permission.MANAGER";
    private static final String PERMISSION = "moe.shizuku.manager.permission.API_V23";

    // Binder delivery used to be fire-and-forget: the pid/uid was recorded as
    // "seen" before the first attempt, so a single transient failure (the app
    // process frozen in the cached state, its provider not published yet, or
    // the server started while the app was in the background) meant the binder
    // never arrived for the rest of that process's lifetime — the app then
    // reported Shizuku as not running although the server was up. Delivery is
    // now recorded only on success, and pid/package failures are retried with
    // backoff while the process is alive.
    private static final long[] RETRY_DELAYS_MS = {1_000L, 3_000L, 9_000L, 27_000L};

    private static final ScheduledExecutorService RETRY_EXECUTOR =
            Executors.newScheduledThreadPool(2, runnable -> {
                Thread thread = new Thread(runnable, "BinderSender-retry");
                thread.setDaemon(true);
                return thread;
            });

    // Binder delivery calls are synchronous provider transactions with no
    // timeout: one to a cached-frozen app process blocks until it thaws.
    // They must therefore never run on observer callback threads (that would
    // exhaust the server binder pool and freeze every other call, including
    // permission checks and exit()) nor on a small shared pool (one frozen
    // app would starve the rest). Each attempt gets its own thread from this
    // cached pool; a genuinely frozen attempt simply parks its thread until
    // the app thaws, by which time delivery completes on its own.
    private static final java.util.concurrent.ExecutorService DELIVERY_EXECUTOR =
            Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "BinderSender-delivery");
                thread.setDaemon(true);
                return thread;
            });

    /** Runs a blocking binder-delivery attempt off any shared/binder thread. */
    public static void submitDelivery(Runnable task) {
        DELIVERY_EXECUTOR.execute(task);
    }

    private static final ConcurrentHashMap<Integer, ScheduledFuture<?>> PENDING_RETRIES =
            new ConcurrentHashMap<>();

    private static ShizukuService sShizukuService;

    private static class ProcessObserver extends ProcessObserverAdapter {

        private static final List<Integer> PID_LIST = new ArrayList<>();

        @Override
        public void onForegroundActivitiesChanged(int pid, int uid, boolean foregroundActivities) throws RemoteException {
            LOGGER.d("onForegroundActivitiesChanged: pid=%d, uid=%d, foregroundActivities=%s", pid, uid, foregroundActivities ? "true" : "false");

            if (!foregroundActivities) {
                return;
            }
            synchronized (PID_LIST) {
                if (PID_LIST.contains(pid)) {
                    return;
                }
            }
            // Never block the observer callback thread on a provider call.
            submitDelivery(() -> attemptSendBinder(uid, pid));
        }

        @Override
        public void onProcessDied(int pid, int uid) {
            LOGGER.d("onProcessDied: pid=%d, uid=%d", pid, uid);

            synchronized (PID_LIST) {
                int index = PID_LIST.indexOf(pid);
                if (index != -1) {
                    PID_LIST.remove(index);
                }
            }
            cancelRetry(pid);
        }

        @Override
        public void onProcessStateChanged(int pid, int uid, int procState) throws RemoteException {
            LOGGER.d("onProcessStateChanged: pid=%d, uid=%d, procState=%d", pid, uid, procState);

            synchronized (PID_LIST) {
                if (PID_LIST.contains(pid)) {
                    return;
                }
            }
            submitDelivery(() -> attemptSendBinder(uid, pid));
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.N)
    private static class UidObserver extends UidObserverAdapter {

        private static final List<Integer> UID_LIST = new ArrayList<>();

        @Override
        public void onUidActive(int uid) throws RemoteException {
            LOGGER.d("onUidCachedChanged: uid=%d", uid);

            uidStarts(uid);
        }

        @Override
        public void onUidCachedChanged(int uid, boolean cached) throws RemoteException {
            LOGGER.d("onUidCachedChanged: uid=%d, cached=%s", uid, Boolean.toString(cached));

            if (!cached) {
                uidStarts(uid);
            }
        }

        @Override
        public void onUidIdle(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidIdle: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidStarts(uid);
        }

        @Override
        public void onUidGone(int uid, boolean disabled) throws RemoteException {
            LOGGER.d("onUidGone: uid=%d, disabled=%s", uid, Boolean.toString(disabled));

            uidGone(uid);
        }

        private void uidStarts(int uid) throws RemoteException {
            synchronized (UID_LIST) {
                if (UID_LIST.contains(uid)) {
                    LOGGER.v("Uid %d already starts", uid);
                    return;
                }
            }
            // Recorded only on success (see attemptSendBinder); a failed
            // uid-based attempt is retried on the next uid event instead of a
            // timer, so we never resurrect a stopped app just to retry.
            submitDelivery(() -> attemptSendBinder(uid, -1));
        }

        private void uidGone(int uid) {
            synchronized (UID_LIST) {
                int index = UID_LIST.indexOf(uid);
                if (index != -1) {
                    UID_LIST.remove(index);
                    LOGGER.v("Uid %d dead", uid);
                }
            }
        }
    }

    /**
     * Attempts one delivery. On success the pid/uid is recorded as delivered
     * (pid-based callers record into PID_LIST here, uid-based into UID_LIST by
     * the caller). On failure a pid-based attempt schedules backoff retries
     * while the process stays alive; uid-based attempts rely on later events.
     *
     * @return true if the binder was handed to a client/manager provider.
     */
    private static boolean attemptSendBinder(int uid, int pid) {
        // Duplicate attempts (several observer events raced) are cheap no-ops.
        if (pid != -1) {
            synchronized (ProcessObserver.PID_LIST) {
                if (ProcessObserver.PID_LIST.contains(pid)) {
                    return true;
                }
            }
        } else {
            synchronized (UidObserver.UID_LIST) {
                if (UidObserver.UID_LIST.contains(uid)) {
                    return true;
                }
            }
        }
        boolean delivered = false;
        try {
            delivered = sendBinder(uid, pid);
        } catch (Throwable tr) {
            LOGGER.e(tr, "sendBinder uid=%d pid=%d", uid, pid);
        }
        if (delivered) {
            if (pid != -1) {
                synchronized (ProcessObserver.PID_LIST) {
                    if (!ProcessObserver.PID_LIST.contains(pid)) {
                        ProcessObserver.PID_LIST.add(pid);
                    }
                }
                cancelRetry(pid);
            } else {
                synchronized (UidObserver.UID_LIST) {
                    if (!UidObserver.UID_LIST.contains(uid)) {
                        UidObserver.UID_LIST.add(uid);
                    }
                }
            }
        } else if (pid != -1) {
            LOGGER.d("binder delivery to pid %d failed, scheduling retry", pid);
            scheduleRetry(uid, pid, 0);
        }
        return delivered;
    }

    private static void scheduleRetry(int uid, int pid, int attempt) {
        if (attempt >= RETRY_DELAYS_MS.length) {
            LOGGER.w("giving up binder retry for pid %d after %d attempts", pid, attempt);
            return;
        }
        ScheduledFuture<?> future = RETRY_EXECUTOR.schedule(() -> {
            PENDING_RETRIES.remove(pid);
            if (!isAlive(pid)) {
                LOGGER.d("pid %d gone, cancel binder retry", pid);
                return;
            }
            // The blocking provider call runs on the delivery pool, not on
            // one of the two scheduler threads.
            submitDelivery(() -> {
                boolean delivered = false;
                try {
                    delivered = sendBinder(uid, pid);
                } catch (Throwable tr) {
                    LOGGER.e(tr, "binder retry uid=%d pid=%d", uid, pid);
                }
                if (delivered) {
                    synchronized (ProcessObserver.PID_LIST) {
                        if (!ProcessObserver.PID_LIST.contains(pid)) {
                            ProcessObserver.PID_LIST.add(pid);
                        }
                    }
                    LOGGER.i("binder delivered to pid %d after retry", pid);
                } else {
                    scheduleRetry(uid, pid, attempt + 1);
                }
            });
        }, RETRY_DELAYS_MS[attempt], TimeUnit.MILLISECONDS);
        ScheduledFuture<?> previous = PENDING_RETRIES.put(pid, future);
        if (previous != null && !previous.isDone()) {
            previous.cancel(false);
        }
    }

    private static void cancelRetry(int pid) {
        ScheduledFuture<?> future = PENDING_RETRIES.remove(pid);
        if (future != null) {
            future.cancel(false);
        }
    }

    private static boolean isAlive(int pid) {
        try {
            Os.kill(pid, 0);
            return true;
        } catch (ErrnoException e) {
            // EPERM means the process exists but we may not signal it.
            return e.errno != OsConstants.ESRCH;
        } catch (Throwable tr) {
            // Unexpected failure: be permissive so a retry still happens; the
            // attempt count is bounded either way.
            return true;
        }
    }

    /**
     * Queues bounded re-attempts for a package whose binder push failed during
     * the server-start sweep (e.g. its process was cached-frozen at that
     * moment). Called by ShizukuService.sendBinderToClient.
     */
    public static void schedulePackageRetry(String packageName, int userId) {
        schedulePackageAttempt(packageName, userId, 0);
    }

    private static void schedulePackageAttempt(String packageName, int userId, int attempt) {
        if (sShizukuService == null || attempt >= RETRY_DELAYS_MS.length) {
            return;
        }
        RETRY_EXECUTOR.schedule(() -> submitDelivery(() -> {
            boolean delivered = false;
            try {
                delivered = ShizukuService.sendBinderToUserApp(sShizukuService, packageName, userId);
            } catch (Throwable tr) {
                LOGGER.e(tr, "package binder retry %s", packageName);
            }
            if (delivered) {
                LOGGER.i("binder delivered to %s after retry", packageName);
            } else {
                schedulePackageAttempt(packageName, userId, attempt + 1);
            }
        }), RETRY_DELAYS_MS[attempt], TimeUnit.MILLISECONDS);
    }

    private static boolean sendBinder(int uid, int pid) throws RemoteException {
        List<String> packages = PackageManagerApis.getPackagesForUidNoThrow(uid);
        if (packages.isEmpty())
            return false;

        LOGGER.d("sendBinder to uid %d: packages=%s", uid, TextUtils.join(", ", packages));

        int userId = uid / 100000;
        for (String packageName : packages) {
            PackageInfo pi = Android17Compat.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS, userId);
            if (pi == null || pi.requestedPermissions == null)
                continue;

            if (ArraysKt.contains(pi.requestedPermissions, PERMISSION_MANAGER)) {
                boolean granted;
                if (pid == -1)
                    granted = Android17Compat.checkPermission(PERMISSION_MANAGER, uid) == PackageManager.PERMISSION_GRANTED;
                else
                    granted = ActivityManagerApis.checkPermission(PERMISSION_MANAGER, pid, uid) == PackageManager.PERMISSION_GRANTED;

                if (granted) {
                    ShizukuService.sendBinderToManager(sShizukuService, userId);
                    return true;
                }
            } else if (ArraysKt.contains(pi.requestedPermissions, PERMISSION)) {
                if (ShizukuService.sendBinderToUserApp(sShizukuService, packageName, userId)) {
                    return true;
                }
                // Another package sharing this uid may still be deliverable.
            }
        }
        return false;
    }

    public static void register(ShizukuService shizukuService) {
        sShizukuService = shizukuService;

        try {
            ActivityManagerApis.registerProcessObserver(new ProcessObserver());
        } catch (Throwable tr) {
            LOGGER.e(tr, "registerProcessObserver");
        }

        if (Build.VERSION.SDK_INT >= 26) {
            int flags = UID_OBSERVER_GONE | UID_OBSERVER_IDLE | UID_OBSERVER_ACTIVE;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags |= UID_OBSERVER_CACHED;
            }
            try {
                ActivityManagerApis.registerUidObserver(new UidObserver(), flags,
                        ActivityManagerHidden.PROCESS_STATE_UNKNOWN,
                        null);
            } catch (Throwable tr) {
                LOGGER.e(tr, "registerUidObserver");
            }
        }
    }
}
