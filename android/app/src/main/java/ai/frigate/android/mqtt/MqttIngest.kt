package ai.frigate.android.mqtt

import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import java.util.UUID

/**
 * Optional MQTT subscription. Frigate publishes `{prefix}/events` and `{prefix}/reviews`.
 * HTTP polling is the path that always works; MQTT is used when a broker is filled in.
 */
class MqttIngest(
    private val onMessage: (topic: String, payload: String) -> Unit,
) {
    private var client: MqttClient? = null

    fun start(host: String, port: Int, prefix: String, user: String = "", password: String = "") {
        stop()
        val mqtt = MqttClient("tcp://$host:$port", "frigate-android-${UUID.randomUUID()}", MemoryPersistence())
        mqtt.setCallback(object : MqttCallback {
            override fun connectionLost(cause: Throwable?) = Unit
            override fun messageArrived(topic: String?, message: MqttMessage?) {
                if (topic != null && message != null) onMessage(topic, String(message.payload))
            }
            override fun deliveryComplete(token: org.eclipse.paho.client.mqttv3.IMqttDeliveryToken?) = Unit
        })
        val options = MqttConnectOptions().apply {
            isAutomaticReconnect = true
            if (user.isNotBlank()) {
                userName = user
                this.password = password.toCharArray()
            }
        }
        mqtt.connect(options)
        mqtt.subscribe("$prefix/#", 0)
        client = mqtt
    }

    fun stop() {
        try {
            client?.disconnect()
        } catch (_: Exception) {
            // already down
        }
        client = null
    }
}
