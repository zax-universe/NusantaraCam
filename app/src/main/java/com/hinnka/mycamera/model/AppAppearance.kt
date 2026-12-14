package com.hinnka.mycamera.model

object AppAppearance {
    // Sampled from the solid yellow shutter in the supplied reference image.
    // NSC default: black-and-white M3 theme with a white highlight.
    const val DEFAULT_ACCENT_COLOR: Int = 0xFFFFFFFF.toInt()

    // Interface accents are opaque; transparency belongs to individual UI states.
    fun opaqueAccent(color: Int): Int = color or 0xFF000000.toInt()
}
