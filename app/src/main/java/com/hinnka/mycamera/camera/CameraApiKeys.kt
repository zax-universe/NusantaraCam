package com.hinnka.mycamera.camera

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.os.Build
import android.util.Range

/**
 * API-30 camera zoom keys, resolved lazily per platform version.
 * On Android 10 (API 29) and below the static fields do not exist in the framework,
 * so a bare reference throws NoSuchFieldError. Version gating here keeps the key
 * lookups safe and gives callers a null to treat as "fallback to SCALER_CROP_REGION".
 */
internal val controlZoomRatioRangeKey: CameraCharacteristics.Key<Range<Float>>? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE else null

internal val captureControlZoomRatioKey: CaptureRequest.Key<Float>? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) CaptureRequest.CONTROL_ZOOM_RATIO else null

internal val captureResultControlZoomRatioKey: CaptureResult.Key<Float>? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) CaptureResult.CONTROL_ZOOM_RATIO else null
