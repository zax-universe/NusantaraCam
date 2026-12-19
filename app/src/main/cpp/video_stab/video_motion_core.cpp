#include "video_motion_core.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>

namespace nsc_stab {
namespace {

constexpr int kMaxWindow = 21 * 21;  // supports windowRadius <= 10

inline float Bilinear(const std::vector<float>& img, int w, int h, float x, float y) {
  x = std::min(std::max(x, 0.f), static_cast<float>(w - 1));
  y = std::min(std::max(y, 0.f), static_cast<float>(h - 1));
  const int x0 = static_cast<int>(x);
  const int y0 = static_cast<int>(y);
  const int x1 = std::min(x0 + 1, w - 1);
  const int y1 = std::min(y0 + 1, h - 1);
  const float fx = x - static_cast<float>(x0);
  const float fy = y - static_cast<float>(y0);
  const float* row0 = &img[static_cast<size_t>(y0) * w];
  const float* row1 = &img[static_cast<size_t>(y1) * w];
  const float top = row0[x0] + (row0[x1] - row0[x0]) * fx;
  const float bottom = row1[x0] + (row1[x1] - row1[x0]) * fx;
  return top + (bottom - top) * fy;
}

inline int ClampInt(int v, int lo, int hi) { return v < lo ? lo : (v > hi ? hi : v); }

// 5-tap binomial blur followed by 2x decimation.
void BlurDecimate(const std::vector<float>& src, int w, int h, std::vector<float>* dst, int* dw,
                  int* dh) {
  static const float k[5] = {1.f / 16, 4.f / 16, 6.f / 16, 4.f / 16, 1.f / 16};
  std::vector<float> tmp(static_cast<size_t>(w) * h);
  for (int y = 0; y < h; ++y) {
    const float* row = &src[static_cast<size_t>(y) * w];
    float* out = &tmp[static_cast<size_t>(y) * w];
    for (int x = 0; x < w; ++x) {
      float acc = 0.f;
      for (int t = -2; t <= 2; ++t) acc += k[t + 2] * row[ClampInt(x + t, 0, w - 1)];
      out[x] = acc;
    }
  }
  *dw = (w + 1) / 2;
  *dh = (h + 1) / 2;
  dst->assign(static_cast<size_t>(*dw) * *dh, 0.f);
  for (int y = 0; y < *dh; ++y) {
    const int sy = y * 2;
    for (int x = 0; x < *dw; ++x) {
      const int sx = x * 2;
      float acc = 0.f;
      for (int t = -2; t <= 2; ++t) acc += k[t + 2] * tmp[static_cast<size_t>(ClampInt(sy + t, 0, h - 1)) * w + sx];
      (*dst)[static_cast<size_t>(y) * *dw + x] = acc;
    }
  }
}

// Scharr derivative scaled so that a linear ramp of slope s yields exactly s per pixel.
void Scharr(const std::vector<float>& img, int w, int h, std::vector<float>* gx,
            std::vector<float>* gy) {
  gx->assign(static_cast<size_t>(w) * h, 0.f);
  gy->assign(static_cast<size_t>(w) * h, 0.f);
  for (int y = 0; y < h; ++y) {
    const int ym = std::max(y - 1, 0);
    const int yp = std::min(y + 1, h - 1);
    const float* r0 = &img[static_cast<size_t>(ym) * w];
    const float* r1 = &img[static_cast<size_t>(y) * w];
    const float* r2 = &img[static_cast<size_t>(yp) * w];
    for (int x = 0; x < w; ++x) {
      const int xm = std::max(x - 1, 0);
      const int xp = std::min(x + 1, w - 1);
      (*gx)[static_cast<size_t>(y) * w + x] =
          (3.f * (r0[xp] - r0[xm]) + 10.f * (r1[xp] - r1[xm]) + 3.f * (r2[xp] - r2[xm])) / 32.f;
      (*gy)[static_cast<size_t>(y) * w + x] =
          (3.f * (r2[xm] - r0[xm]) + 10.f * (r2[x] - r0[x]) + 3.f * (r2[xp] - r0[xp])) / 32.f;
    }
  }
}

}  // namespace

void DownscalePlane(const uint8_t* src, int srcWidth, int srcHeight, int rowStride,
                    int pixelStride, int bytesPerSample, uint8_t* dst, int dstWidth,
                    int dstHeight) {
  const float sx = static_cast<float>(srcWidth) / dstWidth;
  const float sy = static_cast<float>(srcHeight) / dstHeight;
  const int offset = bytesPerSample >= 2 ? 1 : 0;  // high byte of a little-endian 16-bit sample
  std::vector<int> x0(dstWidth), x1(dstWidth), xs(dstWidth);
  for (int x = 0; x < dstWidth; ++x) {
    x0[x] = std::min(static_cast<int>(x * sx), srcWidth - 1);
    x1[x] = std::min(std::max(x0[x] + 1, static_cast<int>((x + 1) * sx)), srcWidth);
    xs[x] = std::max(1, (x1[x] - x0[x]) / 4);
  }
  for (int y = 0; y < dstHeight; ++y) {
    const int y0 = std::min(static_cast<int>(y * sy), srcHeight - 1);
    const int y1 = std::min(std::max(y0 + 1, static_cast<int>((y + 1) * sy)), srcHeight);
    const int ys = std::max(1, (y1 - y0) / 4);
    uint8_t* out = dst + static_cast<size_t>(y) * dstWidth;
    for (int x = 0; x < dstWidth; ++x) {
      int sum = 0;
      int cnt = 0;
      for (int yy = y0; yy < y1; yy += ys) {
        const uint8_t* row = src + static_cast<size_t>(yy) * rowStride + offset;
        for (int xx = x0[x]; xx < x1[x]; xx += xs[x]) {
          sum += row[static_cast<size_t>(xx) * pixelStride];
          ++cnt;
        }
      }
      out[x] = static_cast<uint8_t>((sum + cnt / 2) / std::max(cnt, 1));
    }
  }
}

MotionEstimator::MotionEstimator(int width, int height, const MotionParams& params)
    : width_(width), height_(height), params_(params) {
  params_.windowRadius = ClampInt(params_.windowRadius, 3, 10);
  int levels = 1;
  int w = width;
  int h = height;
  while (levels < params_.maxLevels && std::min(w, h) / 2 >= 32) {
    w = (w + 1) / 2;
    h = (h + 1) / 2;
    ++levels;
  }
  levels_ = levels;
}

MotionEstimator::~MotionEstimator() = default;

void MotionEstimator::BuildPyramid(const uint8_t* gray, Pyramid* out) const {
  out->levels.resize(levels_);
  Level& l0 = out->levels[0];
  l0.w = width_;
  l0.h = height_;
  l0.img.resize(static_cast<size_t>(width_) * height_);
  for (size_t i = 0; i < l0.img.size(); ++i) l0.img[i] = static_cast<float>(gray[i]);
  Scharr(l0.img, l0.w, l0.h, &l0.gx, &l0.gy);
  for (int l = 1; l < levels_; ++l) {
    Level& dst = out->levels[l];
    const Level& src = out->levels[l - 1];
    BlurDecimate(src.img, src.w, src.h, &dst.img, &dst.w, &dst.h);
    Scharr(dst.img, dst.w, dst.h, &dst.gx, &dst.gy);
  }
}

float MotionEstimator::DetectCorners(const Pyramid& pyr, int level, std::vector<float>* xs,
                                     std::vector<float>* ys) const {
  const Level& L = pyr.levels[level];
  const int w = L.w;
  const int h = L.h;
  const int rad = 2;  // 5x5 structure tensor window
  const size_t n = static_cast<size_t>(w) * h;
  std::vector<float> ixx(n), ixy(n), iyy(n), tmp(n);
  for (size_t i = 0; i < n; ++i) {
    ixx[i] = L.gx[i] * L.gx[i];
    ixy[i] = L.gx[i] * L.gy[i];
    iyy[i] = L.gy[i] * L.gy[i];
  }
  auto boxBlur = [&](std::vector<float>& a) {
    for (int y = 0; y < h; ++y) {
      for (int x = 0; x < w; ++x) {
        float acc = 0.f;
        for (int t = -rad; t <= rad; ++t) acc += a[static_cast<size_t>(y) * w + ClampInt(x + t, 0, w - 1)];
        tmp[static_cast<size_t>(y) * w + x] = acc;
      }
    }
    for (int y = 0; y < h; ++y) {
      for (int x = 0; x < w; ++x) {
        float acc = 0.f;
        for (int t = -rad; t <= rad; ++t) acc += tmp[static_cast<size_t>(ClampInt(y + t, 0, h - 1)) * w + x];
        a[static_cast<size_t>(y) * w + x] = acc;
      }
    }
  };
  boxBlur(ixx);
  boxBlur(ixy);
  boxBlur(iyy);
  const float area = static_cast<float>((2 * rad + 1) * (2 * rad + 1));
  const int cell = std::max(8, params_.cellSize >> level);
  const int margin = std::max(4, params_.borderMargin >> level);
  const float toLevel0 = static_cast<float>(1 << level);
  std::vector<float> strength(n, 0.f);
  float strongest = 0.f;
  for (int y = margin; y < h - margin; ++y) {
    for (int x = margin; x < w - margin; ++x) {
      const size_t i = static_cast<size_t>(y) * w + x;
      const float a = ixx[i];
      const float b = ixy[i];
      const float c = iyy[i];
      const float lmin = 0.5f * (a + c - std::sqrt((a - c) * (a - c) + 4.f * b * b)) / area;
      strength[i] = lmin;
      strongest = std::max(strongest, lmin);
    }
  }
  const float threshold = std::min(
      params_.minEigenThreshold,
      std::max(params_.minEigenFloor, params_.adaptiveEigenFraction * strongest));
  for (int cy = margin; cy < h - margin; cy += cell) {
    for (int cx = margin; cx < w - margin; cx += cell) {
      float best = threshold;
      int bx = -1;
      int by = -1;
      const int yEnd = std::min(cy + cell, h - margin);
      const int xEnd = std::min(cx + cell, w - margin);
      for (int y = cy; y < yEnd; ++y) {
        for (int x = cx; x < xEnd; ++x) {
          const float lmin = strength[static_cast<size_t>(y) * w + x];
          if (lmin > best) {
            best = lmin;
            bx = x;
            by = y;
          }
        }
      }
      if (bx >= 0) {
        xs->push_back(static_cast<float>(bx) * toLevel0);
        ys->push_back(static_cast<float>(by) * toLevel0);
      }
    }
  }
  return threshold;
}

bool MotionEstimator::TrackPoint(const Pyramid& tmpl, const Pyramid& target, float px, float py,
                                 float* ox, float* oy, float eigenThreshold, int bottomLevel) const {
  const int r = params_.windowRadius;
  const int side = 2 * r + 1;
  const int count = side * side;
  float tI[kMaxWindow];
  float tIx[kMaxWindow];
  float tIy[kMaxWindow];
  float dx = 0.f;
  float dy = 0.f;
  for (int l = levels_ - 1; l >= bottomLevel; --l) {
    const Level& T = tmpl.levels[l];
    const Level& J = target.levels[l];
    const float scale = 1.f / static_cast<float>(1 << l);
    const float ux = px * scale;
    const float uy = py * scale;
    float gxx = 0.f;
    float gxy = 0.f;
    float gyy = 0.f;
    int k = 0;
    for (int j = -r; j <= r; ++j) {
      for (int i = -r; i <= r; ++i, ++k) {
        const float sx = ux + static_cast<float>(i);
        const float sy = uy + static_cast<float>(j);
        tI[k] = Bilinear(T.img, T.w, T.h, sx, sy);
        tIx[k] = Bilinear(T.gx, T.w, T.h, sx, sy);
        tIy[k] = Bilinear(T.gy, T.w, T.h, sx, sy);
        gxx += tIx[k] * tIx[k];
        gxy += tIx[k] * tIy[k];
        gyy += tIy[k] * tIy[k];
      }
    }
    const float det = gxx * gyy - gxy * gxy;
    if (l == bottomLevel && eigenThreshold > 0.f) {
      const float lmin =
          0.5f * (gxx + gyy - std::sqrt((gxx - gyy) * (gxx - gyy) + 4.f * gxy * gxy)) /
          static_cast<float>(count);
      if (lmin < eigenThreshold) return false;
    }
    if (det > 1e-3f) {
      for (int it = 0; it < params_.maxIterations; ++it) {
        float bx = 0.f;
        float by = 0.f;
        k = 0;
        for (int j = -r; j <= r; ++j) {
          for (int i = -r; i <= r; ++i, ++k) {
            const float jv = Bilinear(J.img, J.w, J.h, ux + dx * scale + static_cast<float>(i),
                                      uy + dy * scale + static_cast<float>(j));
            const float diff = tI[k] - jv;
            bx += diff * tIx[k];
            by += diff * tIy[k];
          }
        }
        const float vx = (gyy * bx - gxy * by) / det;
        const float vy = (-gxy * bx + gxx * by) / det;
        // d is kept in level-0 pixels; the update is in level-l pixels.
        dx += vx / scale;
        dy += vy / scale;
        const float cx = ux + dx * scale;
        const float cy = uy + dy * scale;
        if (cx < -static_cast<float>(r) || cy < -static_cast<float>(r) ||
            cx > static_cast<float>(J.w + r) || cy > static_cast<float>(J.h + r)) {
          return false;
        }
        if (vx * vx + vy * vy < params_.epsilon * params_.epsilon) break;
      }
    } else if (l == bottomLevel) {
      return false;
    }
  }
  *ox = px + dx;
  *oy = py + dy;
  const float m = static_cast<float>(params_.borderMargin) * 0.5f;
  return *ox >= m && *oy >= m && *ox <= static_cast<float>(width_ - 1) - m &&
         *oy <= static_cast<float>(height_ - 1) - m;
}

FrameMotion MotionEstimator::Solve(const std::vector<float>& px, const std::vector<float>& py,
                                   const std::vector<float>& qx, const std::vector<float>& qy) {
  using C = std::complex<float>;
  FrameMotion out;
  const int n = static_cast<int>(px.size());
  out.tracked = n;
  if (n < params_.minInliers) return out;
  const float cx = (static_cast<float>(width_) - 1.f) * 0.5f;
  const float cy = (static_cast<float>(height_) - 1.f) * 0.5f;
  std::vector<C> p(n), q(n);
  for (int i = 0; i < n; ++i) {
    p[i] = C(px[i] - cx, py[i] - cy);
    q[i] = C(qx[i] - cx, qy[i] - cy);
  }
  const float thr2 = params_.inlierThresholdPx * params_.inlierThresholdPx;
  const float minSep = 0.12f * static_cast<float>(std::min(width_, height_));
  const float minSep2 = minSep * minSep;
  auto next = [&]() {
    rng_ ^= rng_ << 13;
    rng_ ^= rng_ >> 17;
    rng_ ^= rng_ << 5;
    return rng_;
  };
  auto countInliers = [&](C a, C b, std::vector<char>* mask) {
    int c = 0;
    for (int i = 0; i < n; ++i) {
      const bool in = std::norm(a * p[i] + b - q[i]) < thr2;
      if (mask) (*mask)[i] = in;
      c += in;
    }
    return c;
  };
  int bestCount = 0;
  C bestA(1.f, 0.f);
  C bestB(0.f, 0.f);
  for (int it = 0; it < params_.ransacIterations; ++it) {
    const int i = static_cast<int>(next() % static_cast<uint32_t>(n));
    const int j = static_cast<int>(next() % static_cast<uint32_t>(n));
    if (i == j) continue;
    const C dp = p[i] - p[j];
    if (std::norm(dp) < minSep2) continue;
    const C a = (q[i] - q[j]) / dp;
    const float mag = std::abs(a);
    if (mag < 1e-3f || std::fabs(std::log(mag)) > params_.maxAbsLogScale ||
        std::fabs(std::arg(a)) > params_.maxAbsRotation) {
      continue;
    }
    const C b = q[i] - a * p[i];
    const int c = countInliers(a, b, nullptr);
    if (c > bestCount) {
      bestCount = c;
      bestA = a;
      bestB = b;
    }
  }
  if (bestCount < params_.minInliers) return out;

  std::vector<char> mask(n, 0);
  C a = bestA;
  C b = bestB;
  int inliers = countInliers(a, b, &mask);
  for (int pass = 0; pass < 3; ++pass) {
    C mp(0.f, 0.f), mq(0.f, 0.f);
    int m = 0;
    for (int i = 0; i < n; ++i) {
      if (!mask[i]) continue;
      mp += p[i];
      mq += q[i];
      ++m;
    }
    if (m < params_.minInliers) return out;
    mp /= static_cast<float>(m);
    mq /= static_cast<float>(m);
    C num(0.f, 0.f);
    float den = 0.f;
    for (int i = 0; i < n; ++i) {
      if (!mask[i]) continue;
      const C dp = p[i] - mp;
      num += (q[i] - mq) * std::conj(dp);
      den += std::norm(dp);
    }
    if (den < 1e-6f) return out;
    a = num / den;
    b = mq - a * mp;
    inliers = countInliers(a, b, &mask);
  }
  const float mag = std::abs(a);
  if (inliers < params_.minInliers || mag < 1e-3f) return out;
  out.tx = b.real();
  out.ty = b.imag();
  out.rotation = std::arg(a);
  out.logScale = std::log(mag);
  out.inliers = inliers;
  out.quality = static_cast<float>(inliers) / static_cast<float>(n);
  return out;
}

void MotionEstimator::TrackLevel(int level, std::vector<float>* px, std::vector<float>* py,
                                 std::vector<float>* qx, std::vector<float>* qy) const {
  std::vector<float> cx, cy;
  const float eigenThreshold = DetectCorners(prev_, level, &cx, &cy);
  for (size_t i = 0; i < cx.size(); ++i) {
    float fx = 0.f, fy = 0.f, bx = 0.f, by = 0.f;
    if (!TrackPoint(prev_, cur_, cx[i], cy[i], &fx, &fy, eigenThreshold, level)) continue;
    if (!TrackPoint(cur_, prev_, fx, fy, &bx, &by, /*eigenThreshold=*/0.f, level)) continue;
    const float ex = bx - cx[i];
    const float ey = by - cy[i];
    // A coarser level is measured with proportionally coarser precision.
    const float tol = params_.forwardBackwardPx * static_cast<float>(1 << level);
    if (ex * ex + ey * ey > tol * tol) continue;
    px->push_back(cx[i]);
    py->push_back(cy[i]);
    qx->push_back(fx);
    qy->push_back(fy);
  }
}

FrameMotion MotionEstimator::AddFrame(const uint8_t* gray) {
  std::swap(prev_, cur_);
  BuildPyramid(gray, &cur_);
  if (!hasPrev_) {
    hasPrev_ = true;
    FrameMotion first;
    first.quality = 1.f;
    return first;
  }
  std::vector<float> px, py, qx, qy;
  // Normal frames track at full resolution. Weak frames (plain walls, sky, night: mostly sensor
  // noise at fine scale) are retried on coarser pyramid levels, where noise averages out and the
  // large structures that do exist become trackable.
  const int maxRetryLevel = std::min(2, levels_ - 1);
  for (int level = 0; level <= maxRetryLevel; ++level) {
    std::vector<float> lpx, lpy, lqx, lqy;
    TrackLevel(level, &lpx, &lpy, &lqx, &lqy);
    if (lpx.size() > px.size()) {
      px.swap(lpx);
      py.swap(lpy);
      qx.swap(lqx);
      qy.swap(lqy);
    }
    if (static_cast<int>(px.size()) >= params_.weakFrameMinTracks) break;
  }
  return Solve(px, py, qx, qy);
}

}  // namespace nsc_stab
