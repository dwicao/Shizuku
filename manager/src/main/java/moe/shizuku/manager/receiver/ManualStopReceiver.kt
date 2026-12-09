package moe.shizuku.manager.receiver

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import moe.shizuku.manager.BuildConfig
import moe.shizuku.manager.adb.AdbStarter
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku

class ManualStopReceiver : AuthenticatedReceiver() {
    override fun onAuthenticated(context: Context, intent: Intent) {
        val applicationId = BuildConfig.APPLICATION_ID
        if (intent.action != "${applicationId}.STOP") return
        // Work from any state: a failed start can leave a zombie server
        // with no binder (state STARTING/CRASHED), where the old
        // isRunning() gate silently did nothing.
        ShizukuStateMachine.set(ShizukuStateMachine.State.STOPPING)
        runCatching { if (Shizuku.pingBinder()) Shizuku.exit() }
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching { AdbStarter.killServer(context.applicationContext) }
                ShizukuStateMachine.update()
            } finally {
                pending.finish()
            }
        }
    }
}