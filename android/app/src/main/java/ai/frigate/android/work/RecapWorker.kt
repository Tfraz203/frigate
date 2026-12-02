package ai.frigate.android.work

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import ai.frigate.android.data.FleetRepository

class RecapWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val repo = FleetRepository(applicationContext)
        val fleet = repo.buildRecap()
        val headline = fleet.recaps.lastOrNull()?.headline ?: "Overnight recap is empty."
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel("frigate-recap", "Overnight recap", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
        val notification = NotificationCompat.Builder(applicationContext, "frigate-recap")
            .setSmallIcon(android.R.drawable.ic_menu_recent_history)
            .setContentTitle("Overnight recap")
            .setContentText(headline)
            .build()
        manager.notify(77, notification)
        return Result.success()
    }
}
