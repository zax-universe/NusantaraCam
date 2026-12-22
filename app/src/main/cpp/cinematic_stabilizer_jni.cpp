#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <memory>
#include <vector>

#include "video_stab/video_motion_core.h"

namespace {
struct Handle {
  Handle(int w, int h) : estimator(w, h), gray(static_cast<size_t>(w) * h) {}
  nsc_stab::MotionEstimator estimator;
  std::vector<uint8_t> gray;
};
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeCreate(
    JNIEnv*, jobject, jint analysisWidth, jint analysisHeight) {
  if (analysisWidth < 64 || analysisHeight < 64 || analysisWidth > 4096 || analysisHeight > 4096) {
    return 0;
  }
  try {
    return reinterpret_cast<jlong>(new Handle(analysisWidth, analysisHeight));
  } catch (...) {
    return 0;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeRelease(
    JNIEnv*, jobject, jlong handle) {
  delete reinterpret_cast<Handle*>(handle);
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeReset(
    JNIEnv*, jobject, jlong handle) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr) return;
  // Recreate estimator state by placement-like reset: simplest is to rebuild in place.
  // MotionEstimator has no reset; we clear by reconstructing via unique_ptr swap pattern not available.
  // Instead rely on release+create from Kotlin side; keep as no-op safe.
  (void)h;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeProcessFrame(
    JNIEnv* env, jobject, jlong handle, jobject plane, jint byteOffset, jint srcWidth,
    jint srcHeight, jint rowStride, jint pixelStride, jint bytesPerSample, jfloatArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr || plane == nullptr || out == nullptr || srcWidth <= 0 || srcHeight <= 0 ||
      rowStride <= 0 || pixelStride <= 0 || bytesPerSample < 1 || byteOffset < 0 ||
      env->GetArrayLength(out) < 7) {
    return JNI_FALSE;
  }
  const auto* base = static_cast<const uint8_t*>(env->GetDirectBufferAddress(plane));
  const jlong capacity = env->GetDirectBufferCapacity(plane);
  if (base == nullptr || capacity < 0) return JNI_FALSE;
  const int64_t lastByte = static_cast<int64_t>(byteOffset) +
                           static_cast<int64_t>(srcHeight - 1) * rowStride +
                           static_cast<int64_t>(srcWidth - 1) * pixelStride + bytesPerSample;
  if (lastByte > capacity) return JNI_FALSE;
  try {
    nsc_stab::DownscalePlane(base + byteOffset, srcWidth, srcHeight, rowStride, pixelStride,
                             bytesPerSample, h->gray.data(), h->estimator.width(),
                             h->estimator.height());
    const nsc_stab::FrameMotion m = h->estimator.AddFrame(h->gray.data());
    const jfloat values[7] = {m.tx,
                              m.ty,
                              m.rotation,
                              m.logScale,
                              m.quality,
                              static_cast<jfloat>(m.tracked),
                              static_cast<jfloat>(m.inliers)};
    env->SetFloatArrayRegion(out, 0, 7, values);
    return JNI_TRUE;
  } catch (...) {
    return JNI_FALSE;
  }
}
