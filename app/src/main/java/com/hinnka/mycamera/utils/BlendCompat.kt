package com.hinnka.mycamera.utils

import android.graphics.BlendMode
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.os.Build

/**
 * Compat for [Paint.setBlendMode] (API 29+) — android.graphics.BlendMode does not exist below
 * API 29, and touching it there (even in a field initializer) crashes with NoClassDefFoundError
 * on Android 8.x. Falls back to Porter-Duff equivalents. PLUS has no exact Porter-Duff match;
 * ADD is the closest additive blend.
 *
 * BlendMode references live inside SDK-gated branches only: ART soft-fails verification of
 * references it cannot resolve, but never executes them below API 29.
 */
internal object BlendCompat {

    private const val MIN_API = Build.VERSION_CODES.Q

    fun applyAdd(paint: Paint) {
        if (Build.VERSION.SDK_INT >= MIN_API) paint.blendMode = BlendMode.PLUS
        else paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
    }

    fun applySrc(paint: Paint) {
        if (Build.VERSION.SDK_INT >= MIN_API) paint.blendMode = BlendMode.SRC
        else paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
    }

    fun applyClear(paint: Paint) {
        if (Build.VERSION.SDK_INT >= MIN_API) paint.blendMode = BlendMode.CLEAR
        else paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }
}
