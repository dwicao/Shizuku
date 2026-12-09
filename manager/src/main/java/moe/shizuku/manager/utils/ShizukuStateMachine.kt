package moe.shizuku.manager.utils

import android.Manifest.permission.WRITE_SECURE_SETTINGS
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import moe.shizuku.manager.ShizukuApplication
import moe.shizuku.manager.ShizukuSettings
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
            listeners.forEach { it(newState) }
            Log.d("ShizukuStateMachine", newState.toString())
        }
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

    fun setDead() = transition {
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