package app.fastgrab

import android.app.Application
import app.fastgrab.core.Downloads

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Downloads.init(this)
    }
}
