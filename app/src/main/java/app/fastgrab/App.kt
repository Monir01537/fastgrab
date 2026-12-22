package app.fastgrab

import android.app.Activity
import android.app.Application
import android.os.Bundle
import app.fastgrab.core.Downloads

/** Counts how often the person came to the app from somewhere else. Moving between its screens does not count. */
object Visits : Application.ActivityLifecycleCallbacks {
    var count = 0
        private set
    private var shown = 0
    private var rebuilding = false

    override fun onActivityStarted(activity: Activity) {
        if (shown++ == 0 && !rebuilding) count++
        rebuilding = false
    }

    override fun onActivityStopped(activity: Activity) {
        shown--
        rebuilding = activity.isChangingConfigurations
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android keeps only five idle connections by default. Fast downloads reuse many more.
        System.setProperty("http.maxConnections", "32")
        Downloads.init(this)
        registerActivityLifecycleCallbacks(Visits)
    }
}
