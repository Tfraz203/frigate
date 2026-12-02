package ai.frigate.android

import android.app.Application
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import ai.frigate.android.work.RecapWorker
import java.util.concurrent.TimeUnit

class FrigateApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val request = PeriodicWorkRequestBuilder<RecapWorker>(24, TimeUnit.HOURS).build()
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "nightly-recap",
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }
}
