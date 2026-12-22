package app.fastgrab

import android.app.Application
import app.fastgrab.core.Downloads

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        // Android keeps only five idle connections by default. Fast downloads reuse many more.
        System.setProperty("http.maxConnections", "32")
        Downloads.init(this)
    }
}
