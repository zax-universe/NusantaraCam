#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <memory>
#include <vector>

#include "video_stab/video_motion_core.h"

namespace {
struct Handle {
  Handle(int w, int h) : estimator(w, h), gray(static_cast<size_t>(w) * h) {}
  nsc_stab::MotionEstimator estimator;
  std::vector<uint8_t> gray;
  // gyro fusion state
  bool hasGyroDelta = false;
  float gyroRx = 0.f; // radians, roll around Z (screen)
  float gyroRy = 0.f; // pitch around X
  float gyroRz = 0.f; // yaw around Y
  float gyroConfidence = 0.f;
  bool horizonEnabled = false;
  float horizonRollRad = 0.f;
  // lookahead/smoothing state (zero-phase over small window)
  static constexpr int kMaxWindow = 8;
  float histTx[kMaxWindow] = {};
  float histTy[kMaxWindow] = {};
  float histR[kMaxWindow] = {};
  float histS[kMaxWindow] = {};
  int histCount = 0;
  int histPos = 0;
  // cumulative path
  float pathX = 0.f, pathY = 0.f, pathR = 0.f, pathS = 0.f;
  float smoothX = 0.f, smoothY = 0.f, smoothR = 0.f, smoothS = 0.f;
  // config
  float maxCropFraction = 0.12f;
  float strength = 1.0f;
  float deadbandPx = 0.35f;
  float smoothingAlpha = 0.08f;
  int lookaheadFrames = 1; // 0..2
  // stats
  int frameCount = 0;
  int gyroUsedCount = 0;
  int visualUsedCount = 0;
  double sumEngineMs = 0.0;
  double maxEngineMs = 0.0;
};

static inline float Clamp(float v, float lo, float hi) { return std::max(lo, std::min(hi, v)); }
static inline float Deadband(float v, float band) {
  const float a = std::abs(v);
  if (a <= band) return 0.f;
  return v - (v > 0.f ? band : -band);
}

// Zero-phase-like smoothing: forward EMA then reverse EMA over buffered window.
// Applied to the last value using a small causal window for realtime (lookahead limited).
static float SmoothZeroPhase(const float* buf, int count, int pos, int window, float alpha) {
  if (count <= 1) return buf[(pos - 1 + window) % window];
  // forward pass over available window
  const int n = std::min(count, window);
  float s = 0.f;
  bool first = true;
  // find oldest in window
  const int start = (count >= window) ? pos : 0;
  for (int k = 0; k < n; ++k) {
    const int idx = (start + k) % window;
    const float v = buf[idx];
    if (first) { s = v; first = false; }
    else s += alpha * (v - s);
  }
  // backward pass (limited to window) for zero-phase effect
  float sb = buf[(start + n - 1) % window];
  for (int k = n - 2; k >= 0; --k) {
    const int idx = (start + k) % window;
    sb += alpha * (buf[idx] - sb);
  }
  // blend forward/backward
  return 0.5f * (s + sb);
}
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
  h->hasGyroDelta = false;
  h->gyroRx = h->gyroRy = h->gyroRz = 0.f;
  h->gyroConfidence = 0.f;
  h->pathX = h->pathY = h->pathR = h->pathS = 0.f;
  h->smoothX = h->smoothY = h->smoothR = h->smoothS = 0.f;
  h->histCount = 0; h->histPos = 0;
  h->frameCount = 0; h->gyroUsedCount = 0; h->visualUsedCount = 0;
  h->sumEngineMs = 0.0; h->maxEngineMs = 0.0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeConfigure(
    JNIEnv*, jobject, jlong handle, jfloat maxCropFraction, jfloat strength,
    jfloat deadbandPx, jfloat smoothingAlpha, jint lookaheadFrames) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr) return;
  h->maxCropFraction = Clamp(maxCropFraction, 0.02f, 0.30f);
  h->strength = Clamp(strength, 0.f, 1.f);
  h->deadbandPx = Clamp(deadbandPx, 0.f, 10.f);
  h->smoothingAlpha = Clamp(smoothingAlpha, 0.01f, 0.8f);
  h->lookaheadFrames = std::max(0, std::min(2, static_cast<int>(lookaheadFrames)));
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeSetGyroDelta(
    JNIEnv*, jobject, jlong handle, jfloat rx, jfloat ry, jfloat rz, jfloat confidence) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr) return;
  h->gyroRx = rx; h->gyroRy = ry; h->gyroRz = rz;
  h->gyroConfidence = Clamp(confidence, 0.f, 1.f);
  h->hasGyroDelta = confidence > 0.05f;
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeSetHorizon(
    JNIEnv*, jobject, jlong handle, jboolean enabled, jfloat rollRad) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr) return;
  h->horizonEnabled = enabled == JNI_TRUE;
  h->horizonRollRad = rollRad;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeProcessFrame(
    JNIEnv* env, jobject, jlong handle, jobject plane, jint byteOffset, jint srcWidth,
    jint srcHeight, jint rowStride, jint pixelStride, jint bytesPerSample, jfloatArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr || plane == nullptr || out == nullptr || srcWidth <= 0 || srcHeight <= 0 ||
      rowStride <= 0 || pixelStride <= 0 || bytesPerSample < 1 || byteOffset < 0 ||
      env->GetArrayLength(out) < 11) {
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
    const nsc_stab::FrameMotion visual = h->estimator.AddFrame(h->gray.data());

    // --- Fusion ---
    float fusedTx = visual.tx;
    float fusedTy = visual.ty;
    float fusedR = visual.rotation;
    float fusedS = visual.logScale;
    float fusedQuality = visual.quality;
    int source = 0; // 0=visual 1=gyro 2=hybrid

    const float vq = Clamp(visual.quality, 0.f, 1.f);
    const bool visualGood = (vq >= 0.25f && visual.inliers >= 8);
    const bool gyroGood = h->hasGyroDelta && h->gyroConfidence > 0.15f;

    if (gyroGood) {
      // Convert gyro rotation (radians) to analysis-pixel translation approximation.
      // Approx focal length in analysis pixels (typical wide camera ~0.9 * width).
      const float focalPx = static_cast<float>(h->estimator.width()) * 0.9f;
      // gyroRy ~ pitch -> vertical translation, gyroRz ~ yaw -> horizontal translation
      // Sign convention matches visual motion (content displacement in analysis pixels).
      const float gyroTx = -h->gyroRz * focalPx;
      const float gyroTy = h->gyroRy * focalPx;
      const float gyroR = -h->gyroRx; // roll
      const float gyroS = 0.f; // gyro doesn't observe scale

      if (visualGood) {
        // Hybrid: gyro for rotation/translation primary, visual refines and provides scale.
        const float gw = Clamp(0.55f + 0.35f * h->gyroConfidence, 0.55f, 0.92f);
        const float vw = 1.f - gw;
        fusedTx = gw * gyroTx + vw * visual.tx;
        fusedTy = gw * gyroTy + vw * visual.ty;
        fusedR  = gw * gyroR  + vw * visual.rotation;
        fusedS  = 0.2f * gyroS + 0.8f * visual.logScale; // scale mostly visual
        fusedQuality = Clamp(0.6f * h->gyroConfidence + 0.4f * vq, 0.f, 1.f);
        source = 2;
        h->gyroUsedCount++; h->visualUsedCount++;
      } else {
        // Gyro-only fallback when visual is poor
        fusedTx = gyroTx; fusedTy = gyroTy; fusedR = gyroR; fusedS = 0.f;
        fusedQuality = Clamp(h->gyroConfidence * 0.75f, 0.f, 1.f);
        source = 1;
        h->gyroUsedCount++;
      }
    } else {
      // Visual-only fallback (original behavior)
      fusedTx = visual.tx; fusedTy = visual.ty; fusedR = visual.rotation; fusedS = visual.logScale;
      fusedQuality = vq;
      source = 0;
      if (visualGood) h->visualUsedCount++;
    }

    // Horizon lock: bias rotation correction toward leveling roll.
    if (h->horizonEnabled) {
      // horizonRollRad is current device roll; counter it gently.
      const float horizonTarget = -h->horizonRollRad * 0.35f; // partial correction, avoid over-lock
      fusedR = fusedR * 0.7f + horizonTarget * 0.3f;
    }

    // --- Path accumulation + zero-phase smoothing over small lookahead window ---
    const float trust = (fusedQuality < 0.15f) ? 0.f : Clamp((fusedQuality - 0.15f) / 0.35f, 0.f, 1.f);
    const float dx = Deadband(fusedTx, h->deadbandPx) * trust;
    const float dy = Deadband(fusedTy, h->deadbandPx) * trust;
    const float dr = Deadband(fusedR, h->deadbandPx / 500.f) * trust;
    const float ds = Deadband(fusedS, h->deadbandPx / 1000.f) * trust;

    h->pathX += dx; h->pathY += dy; h->pathR += dr; h->pathS += ds;

    // push into history
    const int w = Handle::kMaxWindow;
    h->histTx[h->histPos] = h->pathX;
    h->histTy[h->histPos] = h->pathY;
    h->histR[h->histPos] = h->pathR;
    h->histS[h->histPos] = h->pathS;
    h->histPos = (h->histPos + 1) % w;
    if (h->histCount < w) h->histCount++;

    const int window = std::max(2, std::min(w, h->lookaheadFrames + 2));
    const float alpha = Clamp(h->smoothingAlpha + (1.f - trust) * 0.10f, 0.02f, 0.35f);
    float targetSmoothX = SmoothZeroPhase(h->histTx, h->histCount, h->histPos, w, alpha);
    float targetSmoothY = SmoothZeroPhase(h->histTy, h->histCount, h->histPos, w, alpha);
    float targetSmoothR = SmoothZeroPhase(h->histR, h->histCount, h->histPos, w, alpha);
    float targetSmoothS = SmoothZeroPhase(h->histS, h->histCount, h->histPos, w, alpha);
    // Also apply EMA toward zero-phase target for stability
    h->smoothX += alpha * (targetSmoothX - h->smoothX);
    h->smoothY += alpha * (targetSmoothY - h->smoothY);
    h->smoothR += alpha * (targetSmoothR - h->smoothR);
    h->smoothS += alpha * (targetSmoothS - h->smoothS);

    float cx = (h->smoothX - h->pathX) * h->strength;
    float cy = (h->smoothY - h->pathY) * h->strength;
    float cr = (h->smoothR - h->pathR) * h->strength;
    float cs = (h->smoothS - h->pathS) * h->strength;

    // Inscribed crop guarantee: limit correction so warped quad stays inside frame.
    const float maxCrop = h->maxCropFraction;
    const float halfW = static_cast<float>(h->estimator.width()) * 0.5f;
    const float halfH = static_cast<float>(h->estimator.height()) * 0.5f;
    const float maxTxN = maxCrop * 2.f;
    const float maxTyN = maxCrop * 2.f;
    float txN = Clamp(cx / halfW, -maxTxN, maxTxN);
    float tyN = Clamp(-(cy / halfH), -maxTyN, maxTyN);
    const float maxRot = maxCrop * 1.5f;
    cr = Clamp(cr, -maxRot, maxRot);
    const float maxScaleLog = maxCrop * 0.8f;
    cs = Clamp(cs, -maxScaleLog, maxScaleLog);

    // Bias path back when clamped to prevent runaway drift.
    const float clampedX = txN * halfW;
    const float clampedY = -(tyN * halfH);
    if (std::abs(cx) > 1e-3f) h->pathX += (cx - clampedX) * 0.15f;
    if (std::abs(cy) > 1e-3f) h->pathY += (cy - clampedY) * 0.15f;

    // Inscribed scale: ensure scale never reveals border
    float scale = std::exp(cs);
    const float minScale = 1.f - maxCrop;
    const float maxScale = 1.f + maxCrop;
    scale = Clamp(scale, minScale, maxScale);

    // Additional inscribed guarantee: compute worst-case corner excursion from rotation+translation
    // and clamp scale/translation to keep inside.
    const float absCos = std::abs(std::cos(cr));
    const float absSin = std::abs(std::sin(cr));
    // normalized half extents after rotation
    const float rotExtentX = absCos * 1.f + absSin * (static_cast<float>(h->estimator.height()) / static_cast<float>(h->estimator.width()));
    const float rotExtentY = absSin * (static_cast<float>(h->estimator.width()) / static_cast<float>(h->estimator.height())) + absCos * 1.f;
    const float needScaleX = (1.f + std::abs(txN)) / std::max(0.001f, rotExtentX);
    const float needScaleY = (1.f + std::abs(tyN)) / std::max(0.001f, rotExtentY);
    const float needScale = std::max(needScaleX, needScaleY);
    if (scale < needScale) scale = Clamp(needScale, minScale, 1.f + maxCrop);
    // final clamp: ensure we don't zoom out past 1+maxCrop (would show edges) - prefer slight overcrop
    scale = Clamp(scale, 1.f, 1.f + maxCrop);

    h->frameCount++;

    // out: tx,ty,rot,logScale,quality,tracked,inliers, src, fusedTxN, fusedTyN, scale
    const jfloat values[11] = {
        fusedTx, fusedTy, fusedR, fusedS, fusedQuality,
        static_cast<jfloat>(visual.tracked),
        static_cast<jfloat>(visual.inliers),
        static_cast<jfloat>(source),
        txN, tyN, scale
    };
    env->SetFloatArrayRegion(out, 0, 11, values);
    // consume gyro delta (single-use per frame)
    h->hasGyroDelta = false;
    h->gyroConfidence = 0.f;
    return JNI_TRUE;
  } catch (...) {
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_com_hinnka_mycamera_cinematic_CinematicNativeBridge_nativeGetStats(
    JNIEnv* env, jobject, jlong handle, jintArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (h == nullptr || out == nullptr || env->GetArrayLength(out) < 4) return;
  const jint v[4] = { h->frameCount, h->gyroUsedCount, h->visualUsedCount, h->lookaheadFrames };
  env->SetIntArrayRegion(out, 0, 4, v);
}
