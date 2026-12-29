package com.tajchert.trefoil.readaloud

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The app's one [ReadAloudController]. Created on the first read, so nothing starts for a user who never taps Read aloud.
 * Reading stops and the engine is released when the app leaves the foreground (not on rotation) and a missing speech engine is reported once with a toast.
 */
object ReadAloud {
    @Volatile private var instance: ReadAloudController? = null

    /** The controller if anything was ever read; stopping needs no engine to be started. */
    fun existing(): ReadAloudController? = instance

    fun get(context: Context): ReadAloudController = instance ?: synchronized(this) {
        instance ?: ReadAloudController.forContext(context).also { controller ->
            val app = context.applicationContext as Application
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStopped(activity: Activity) { if (!activity.isChangingConfigurations) controller.release() }
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
            CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                controller.state.map { it.unavailable }.distinctUntilChanged().collect { unavailable ->
                    if (unavailable) {
                        Toast.makeText(app, "Read aloud is not available: this device has no working speech engine.", Toast.LENGTH_LONG).show()
                        controller.clearUnavailable()
                    }
                }
            }
            instance = controller
        }
    }
}
