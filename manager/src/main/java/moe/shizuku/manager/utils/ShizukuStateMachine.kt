package moe.shizuku.manager.utils

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.receiver.ShizukuReceiverStarter
import rikka.shizuku.Shizuku

private val appContext = ShizukuApplication.appContext

object ShizukuStateMachine {

    enum class State { STARTING, RUNNING, STOPPING, STOPPED, CRASHED }

    private var state = AtomicReference<State>(State.STOPPED)
    private val listeners = CopyOnWriteArrayList<(State) -> Unit>()

    // A start that never delivers a binder (server failed to launch, or is
    // a zombie process) used to leave the state in STARTING forever: every
    // Start tap then answered "already starting" and Stop (gated on
    // RUNNING) silently did nothing. The watchdog re-probes after a start
    // timeout so the user can always retry; the generation counter makes
    // stale watchdog firings harmless.
    private const val START_TIMEOUT_MS = 70_000L
    private val startGeneration = AtomicLong(0)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var startingAtMs = 0L

    fun isStartStale(maxMs: Long = START_TIMEOUT_MS): Boolean =
        get() == State.STARTING && startingAtMs > 0 && System.currentTimeMillis() - startingAtMs >= maxMs

    // Crash-restart bookkeeping. A server that dies on its own (OOM/phantom
    // kill by the OEM) transitions RUNNING -> CRASHED; that is never a user
    // intent to stop (user stops go through STOPPING), so it schedules a
    // restart through the normal starter path. Crashes are only counted as
    // "unstable" when the previous run was short-lived, so a healthy server
    // that ran for a long time always gets a prompt first retry, while a
    // crash-loop backs off and eventually gives up to the pending alert.
    private val unstableCrashes = AtomicInteger(0)
    private val restartGeneration = AtomicLong(0)

    @Volatile
    private var runningSinceMs = 0L

    private const val MAX_UNSTABLE_CRASHES = 8
    private const val STABLE_RUN_MS = 60_000L

    init {
        Shizuku.addBinderReceivedListenerSticky(
            Shizuku.OnBinderReceivedListener { set(State.RUNNING) }
        )
        Shizuku.addBinderDeadListener(
            Shizuku.OnBinderDeadListener { setDead() }
        )
    }

    fun get(): State = state.get()

    private fun transition(transform: (State) -> State) {
        val oldState = state.getAndUpdate(transform)
        val newState = transform(oldState)
        if(oldState != newState) {
            if (newState == State.RUNNING) {
                runningSinceMs = SystemClock.elapsedRealtime()
            }
            listeners.forEach { it(newState) }
            Log.d("ShizukuStateMachine", newState.toString())
        }
    }

    private fun scheduleCrashRestart() {
        val now = SystemClock.elapsedRealtime()
        val stableRun = runningSinceMs > 0 && now - runningSinceMs >= STABLE_RUN_MS
        val unstable = if (stableRun) {
            unstableCrashes.set(0)
            0
        } else {
            unstableCrashes.incrementAndGet()
        }
        if (unstable > MAX_UNSTABLE_CRASHES) {
            Log.w(
                "ShizukuStateMachine",
                "Server crash-looping ($unstable unstable crashes); leaving restart to the user"
            )
            runCatching { ShizukuSettings.setWatchdogAlertPending(true) }
            return
        }
        val backoffSeconds = (5L shl unstable.coerceAtMost(7)).coerceAtMost(600)
        val generation = restartGeneration.incrementAndGet()
        Log.i("ShizukuStateMachine", "Scheduling automatic restart in ${backoffSeconds}s (unstable=$unstable)")
        mainHandler.postDelayed({
            if (restartGeneration.get() != generation) return@postDelayed
            val current = get()
            if (current == State.RUNNING || current == State.STOPPING) return@postDelayed
            Log.i("ShizukuStateMachine", "Attempting automatic restart after crash")
            runCatching { ShizukuReceiverStarter.start(appContext) }
                .onFailure { Log.w("ShizukuStateMachine", "Crash restart attempt failed", it) }
        }, backoffSeconds * 1000L)
    }

    fun set(newState: State) {
        val generation = startGeneration.incrementAndGet()
        if (newState == State.STARTING) {
            startingAtMs = System.currentTimeMillis()
        }
        transition { newState }
        if (newState == State.STARTING) {
            mainHandler.postDelayed({
                if (startGeneration.get() == generation && get() == State.STARTING) {
                    Log.w("ShizukuStateMachine", "Start timed out without binder; re-probing state")
                    update()
                }
            }, START_TIMEOUT_MS)
        }
    }

    fun setDead() {
        val before = get()
        transition {
            when (it) {
                State.RUNNING -> State.CRASHED
                State.STOPPING -> {
                    try {
                        val permissionGranted = appContext.checkSelfPermission(WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED
                        val shouldDisableUsbDebugging = permissionGranted && ShizukuSettings.getAutoDisableUsbDebugging()
                        if (shouldDisableUsbDebugging) {
                            Settings.Global.putInt(appContext.contentResolver, Settings.Global.ADB_ENABLED, 0)
                        }
                    } catch (e: Exception) {
                        Log.w("ShizukuStateMachine", "Failed to disable USB debugging", e)
                    }
                    State.STOPPED
                }
                // Binder died (or never arrived) mid-start: the start failed.
                // Keeping STARTING here trapped the user — Start answered
                // "already starting" forever and Stop did nothing.
                State.STARTING -> State.STOPPED
                else -> it
            }
        }
        // Only an unsolicited death schedules a restart; user stops
        // (STOPPING) and failed starts (STARTING -> STOPPED) never do.
        if (before == State.RUNNING && get() == State.CRASHED) {
            scheduleCrashRestart()
        }
    }

    fun update(): State {
        val state = if (Shizuku.pingBinder()) State.RUNNING else State.STOPPED
        set(state)
        return state
    }

    fun isRunning(): Boolean {
        return get() == State.RUNNING
    }

    fun isDead(): Boolean {
        return (get() == State.STOPPED || get() == State.CRASHED) 
    }

    fun addListener(listener: (State) -> Unit) {
        listeners.add(listener)
        listener(state.get())
    }

    fun removeListener(listener: (State) -> Unit) {
        listeners.remove(listener)
    }

    fun asFlow(): Flow<State> = callbackFlow {
        val listener: (State) -> Unit = { trySend(it).isSuccess }
        addListener(listener)
        awaitClose { removeListener(listener) }
    }

}