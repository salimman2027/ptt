package com.nq.callptt.net

import org.json.JSONObject

object Ports {
    /** Presence + signaling (JSON over UDP). */
    const val CONTROL = 45670
    /** Real-time audio (PCM 16 kHz mono, 20 ms frames over UDP). */
    const val AUDIO = 45672
}

const val NSD_SERVICE_TYPE = "_nqptt._udp."

object MsgType {
    const val HELLO = "HELLO"
    const val BYE = "BYE"
    const val INVITE = "INVITE"
    const val ACCEPT = "ACCEPT"
    const val REJECT = "REJECT"
    const val BUSY = "BUSY"
    const val END = "END"
    const val PTT_START = "PTT_START"
    const val PTT_END = "PTT_END"
    const val NOTIFY = "NOTIFY"
    const val VM_START = "VM_START"
    const val VM_END = "VM_END"
}

data class ControlMessage(
    val type: String,
    val from: String,
    val name: String = "",
    val code: String = "",
    val dept: String = "",
    val device: String = "",
    val callId: String? = null,
    val channel: String? = null,
    val text: String? = null,
    val reply: Boolean = false,
    val ts: Long = System.currentTimeMillis()
) {
    fun encode(): ByteArray = toJson().toString().toByteArray(Charsets.UTF_8)

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("app", APP_TAG)
        o.put("v", 1)
        o.put("t", type)
        o.put("from", from)
        o.put("name", name)
        o.put("code", code)
        o.put("dept", dept)
        o.put("dev", device)
        o.put("ts", ts)
        o.put("reply", reply)
        callId?.let { o.put("cid", it) }
        channel?.let { o.put("ch", it) }
        text?.let { o.put("txt", it) }
        return o
    }

    companion object {
        private const val APP_TAG = "NQPTT"

        fun decode(data: ByteArray, length: Int): ControlMessage? = try {
            fromJson(JSONObject(String(data, 0, length, Charsets.UTF_8)))
        } catch (e: Exception) {
            null
        }

        fun fromJson(o: JSONObject): ControlMessage? = try {
            if (o.optString("app") != APP_TAG) null
            else ControlMessage(
                type = o.getString("t"),
                from = o.getString("from"),
                name = o.optString("name"),
                code = o.optString("code"),
                dept = o.optString("dept"),
                device = o.optString("dev"),
                callId = o.optString("cid").ifEmpty { null },
                channel = o.optString("ch").ifEmpty { null },
                text = o.optString("txt").ifEmpty { null },
                reply = o.optBoolean("reply"),
                ts = o.optLong("ts")
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** How a peer is reached: directly on the local Wi-Fi, or through the NQ Call server over the internet. */
enum class Via { LAN, SERVER }

data class Peer(
    val deviceId: String,
    val name: String,
    val code: String,
    val department: String,
    val deviceName: String,
    val ip: String,
    val lastSeen: Long,
    val online: Boolean,
    val via: Via = Via.LAN,
    /** Server-assigned connection number used to route audio (internet mode only). */
    val relayNo: Int = 0
) {
    val addressLabel: String
        get() = if (via == Via.SERVER) "عبر الإنترنت" else ip

    val initials: String
        get() = name.trim().split(" ").filter { it.isNotEmpty() }.take(2)
            .joinToString("") { it.take(1) }.ifEmpty { "?" }

    companion object {
        fun fromMessage(m: ControlMessage, ip: String) = Peer(
            deviceId = m.from, name = m.name, code = m.code, department = m.dept,
            deviceName = m.device, ip = ip, lastSeen = System.currentTimeMillis(), online = true
        )
    }
}
