package ai.frigate.android.monitor

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.frigate.android.MainActivity
import ai.frigate.android.R
import ai.frigate.android.data.FleetRepository
import ai.frigate.android.mqtt.MqttIngest
import ai.frigate.nvr.Severity
import ai.frigate.nvr.groupEvents
import ai.frigate.nvr.ingestEvents
import ai.frigate.nvr.parseFrigateEventPayload
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MonitorService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private val seen = mutableSetOf<String>()
    private val mqtt = mutableListOf<MqttIngest>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification("Watching Frigate nodes")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        if (job == null) {
            val repo = FleetRepository(applicationContext)
            startMqtt(repo)
            job = scope.launch {
                while (isActive) {
                    val next = try {
                        repo.poll(repo.load())
                    } catch (_: Exception) {
                        null
                    }
                    val fresh = next?.alerts?.lastOrNull {
                        !it.acknowledged && it.severity == Severity.URGENT && seen.add(it.id)
                    }
                    if (fresh != null) {
                        notify(fresh.summary, fresh.severity.name)
                    }
                    delay(20_000)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        mqtt.forEach { it.stop() }
        mqtt.clear()
        super.onDestroy()
    }

    private fun startMqtt(repo: FleetRepository) {
        val zone = ZoneId.systemDefault()
        repo.load().nodes.filter { it.mqttHost.isNotBlank() && !it.demo }.forEach { node ->
            val ingest = MqttIngest { topic, payload ->
                if (!topic.endsWith("/events")) return@MqttIngest
                val event = try {
                    parseFrigateEventPayload(payload, node.id, node.siteId)
                } catch (_: Exception) {
                    null
                } ?: return@MqttIngest
                repo.update { current ->
                    val events = ingestEvents(
                        current.events,
                        listOf(event),
                        current.rules,
                        current.zones,
                        zone,
                        current.knownSubjects,
                    )
                    current.copy(events = events.takeLast(500), alerts = groupEvents(events))
                }
            }
            try {
                ingest.start(node.mqttHost, node.mqttPort, node.mqttPrefix)
                mqtt.add(ingest)
            } catch (_: Exception) {
                // HTTP polling still covers this node.
            }
        }
    }

    private fun notify(text: String, severity: String) {
        val manager = getSystemService(NotificationManager::class.java)
        val alert = NotificationCompat.Builder(this, ALERTS)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(severity.lowercase().replaceFirstChar { it.uppercase() })
            .setContentText(text)
            .setContentIntent(openIntent())
            .setAutoCancel(true)
            .build()
        manager.notify(text.hashCode(), alert)
    }

    private fun buildNotification(text: String): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Frigate nodes", NotificationManager.IMPORTANCE_LOW))
            manager.createNotificationChannel(NotificationChannel(ALERTS, "Frigate alerts", NotificationManager.IMPORTANCE_HIGH))
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent())
            .build()
    }

    private fun openIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java)
        return PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
    }

    companion object {
        private const val CHANNEL = "frigate-watch"
        private const val ALERTS = "frigate-alerts"
        private const val NOTIFICATION_ID = 42

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, MonitorService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MonitorService::class.java))
        }
    }
}
