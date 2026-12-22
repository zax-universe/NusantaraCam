package com.hinnka.mycamera.cinematic

import android.opengl.GLES20
import com.hinnka.mycamera.data.UserPreferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey

enum class CinematicHorizonMode(val label: String) {
    OFF("Off"),
    ON("On"),
}

object CinematicConfig {
    val strengthPref = stringPreferencesKey("cinematic_stabilization_strength")
    val showIndicatorPref = booleanPreferencesKey("cinematic_show_indicator")
    val horizonPref = stringPreferencesKey("cinematic_horizon_mode")

    fun strength(prefs: UserPreferences): CinematicStrength =
        runCatching { CinematicStrength.valueOf(prefs.raw[strengthPref] ?: CinematicStrength.HIGH.name) }
            .getOrDefault(CinematicStrength.HIGH)

    fun horizonMode(prefs: UserPreferences): CinematicHorizonMode =
        runCatching { CinematicHorizonMode.valueOf(prefs.raw[horizonPref] ?: CinematicHorizonMode.OFF.name) }
            .getOrDefault(CinematicHorizonMode.OFF)
}

data class GpuCapability(
    val renderer: String,
    val vendor: String,
    val tier: CinematicQualityTier,
)

fun detectGpuCapability(): GpuCapability {
    val renderer = runCatching { GLES20.glGetString(GLES20.GL_RENDERER) ?: "" }.getOrDefault("")
    val vendor = runCatching { GLES20.glGetString(GLES20.GL_VENDOR) ?: "" }.getOrDefault("")
    val r = renderer.lowercase()
    val tier = when {
        r.contains("adreno (tm) 8") || r.contains("adreno (tm) 7") || r.contains("adreno 8") || r.contains("adreno 7") ||
            r.contains("mali-g7") || r.contains("mali-g9") || r.contains("xclipse") ||
            r.contains("apple") || r.contains("dimensity 9") || r.contains("dimensity 8") -> CinematicQualityTier.FULL
        r.contains("adreno (tm) 6") || r.contains("adreno 6") || r.contains("mali-g5") || r.contains("mali-g6") ||
            r.contains("dimensity 7") || r.contains("powervr b") -> CinematicQualityTier.MEDIUM
        r.isBlank() -> CinematicQualityTier.MEDIUM
        else -> CinematicQualityTier.LIGHT
    }
    return GpuCapability(renderer = renderer, vendor = vendor, tier = tier)
}

fun configForTier(tier: CinematicQualityTier, strength: CinematicStrength): CinematicEngineConfig {
    return CinematicEngineConfig(tier = tier, strength = strength)
}
