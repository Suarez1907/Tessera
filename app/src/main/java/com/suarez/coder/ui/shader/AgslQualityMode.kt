package com.suarez.coder.ui.shader

/**
 * AGSL Sapphire Studio quality contract. Shared by the shader engine, the telemetry clock and Settings.
 * POWER_SAVE_0FPS is a real frame lock: no ticker frame is produced while it is selected.
 */
enum class AgslQualityMode(val label: String) {
    FULL_120HZ("120 Hz"),
    BALANCED_60HZ("60 Hz"),
    POWER_SAVE_0FPS("0 FPS"),
    ;


    companion object {
        /** Safe parse: unknown, blank or null names fall back to [FULL_120HZ]. */
        fun from(name: String?): AgslQualityMode {
            val key = name?.trim()?.uppercase().orEmpty()
            if (key.isEmpty()) return FULL_120HZ
            return entries.firstOrNull { it.name == key } ?: FULL_120HZ
        }
    }
}
