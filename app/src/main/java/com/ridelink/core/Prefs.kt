package com.ridelink.core

import android.content.Context
import com.ridelink.audio.bluetooth.AudioRouteMode
import org.json.JSONObject
import java.util.UUID

enum class WifiDirectRole { OFF, LEADER, MEMBER }

data class RideConfig(
    val riderName: String,
    val groupCode: String,
    val mode: AudioRouteMode = AudioRouteMode.INTERCOM,
    val useLan: Boolean = true,
    val wifiDirectRole: WifiDirectRole = WifiDirectRole.OFF,
    val useInternet: Boolean = true,
    val sfuUrl: String = "",
    val tokenUrl: String = "",
    /** VOX: dB above wind/engine noise floor that opens the mic. Lower = more sensitive. */
    val voxMarginDb: Float = 9f,
    /** Music level while anyone talks (voice priority). */
    val duckLevel: Float = 0.16f,
    val musicVolume: Float = 0.8f,
    val preferredHelmet: String? = null,
)

/** Result of the Bluetooth compatibility test for one helmet. */
data class HelmetProfile(
    val address: String,
    val name: String,
    val micOk: Boolean,
    val speakerOk: Boolean,
    val mediaOk: Boolean?,
    val voiceConnectMs: Long?,
    val switchMs: Long?,
    val recommendedMode: AudioRouteMode,
    val latencyTrimMs: Int = 0,
    val testedAt: Long = System.currentTimeMillis(),
) {
    fun toJson() = JSONObject().apply {
        put("address", address); put("name", name); put("micOk", micOk); put("speakerOk", speakerOk)
        put("mediaOk", mediaOk ?: JSONObject.NULL); put("voiceConnectMs", voiceConnectMs ?: -1)
        put("switchMs", switchMs ?: -1); put("mode", recommendedMode.name); put("trim", latencyTrimMs); put("at", testedAt)
    }.toString()

    companion object {
        fun fromJson(s: String) = JSONObject(s).let { j ->
            HelmetProfile(j.getString("address"), j.getString("name"), j.getBoolean("micOk"), j.getBoolean("speakerOk"),
                if (j.isNull("mediaOk")) null else j.getBoolean("mediaOk"),
                j.getLong("voiceConnectMs").takeIf { it >= 0 }, j.getLong("switchMs").takeIf { it >= 0 },
                AudioRouteMode.valueOf(j.getString("mode")), j.optInt("trim"), j.getLong("at"))
        }
    }
}

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("ridelink", Context.MODE_PRIVATE)

    /** Stable rider id, the same on the LAN link and as the SFU identity (used for de-duplication). */
    val riderId: UUID = sp.getString("riderId", null)?.let(UUID::fromString)
        ?: UUID.randomUUID().also { sp.edit().putString("riderId", it.toString()).apply() }

    fun loadConfig() = RideConfig(
        riderName = sp.getString("name", "Rider") ?: "Rider",
        groupCode = sp.getString("group", "RIDE1") ?: "RIDE1",
        mode = runCatching { AudioRouteMode.valueOf(sp.getString("mode", "INTERCOM")!!) }.getOrDefault(AudioRouteMode.INTERCOM),
        useLan = sp.getBoolean("lan", true),
        wifiDirectRole = runCatching { WifiDirectRole.valueOf(sp.getString("p2p", "OFF")!!) }.getOrDefault(WifiDirectRole.OFF),
        useInternet = sp.getBoolean("net", true),
        sfuUrl = sp.getString("sfuUrl", "") ?: "",
        tokenUrl = sp.getString("tokenUrl", "") ?: "",
        voxMarginDb = sp.getFloat("vox", 9f),
        duckLevel = sp.getFloat("duck", 0.16f),
        musicVolume = sp.getFloat("musicVol", 0.8f),
        preferredHelmet = sp.getString("helmet", null),
    )

    fun saveConfig(c: RideConfig) = sp.edit()
        .putString("name", c.riderName).putString("group", c.groupCode).putString("mode", c.mode.name)
        .putBoolean("lan", c.useLan).putString("p2p", c.wifiDirectRole.name).putBoolean("net", c.useInternet)
        .putString("sfuUrl", c.sfuUrl).putString("tokenUrl", c.tokenUrl)
        .putFloat("vox", c.voxMarginDb).putFloat("duck", c.duckLevel).putFloat("musicVol", c.musicVolume)
        .putString("helmet", c.preferredHelmet).apply()

    fun helmetProfile(address: String?): HelmetProfile? =
        address?.let { sp.getString("helmet:$it", null) }?.let { runCatching { HelmetProfile.fromJson(it) }.getOrNull() }

    fun saveHelmetProfile(p: HelmetProfile) = sp.edit().putString("helmet:${p.address}", p.toJson()).apply()
}
