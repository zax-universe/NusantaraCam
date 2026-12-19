// Offline camera-motion estimator used by the gallery video editor's stabilizer.
//
// Pure C++17, no OpenCV and no JNI, so it can be unit-tested on a desktop.
//
// Pipeline per frame (prev -> cur):
//   1. Shi-Tomasi corners on the previous frame, one per grid cell (even coverage).
//   2. Pyramidal Lucas-Kanade tracking prev -> cur, then cur -> prev (forward-backward check).
//   3. RANSAC over 2-point similarity hypotheses, then least-squares refit on the inliers.
//
// The output is the *content* motion between consecutive frames as a 4-DOF similarity
//     q = a * p + b       (complex numbers, p/q measured from the image centre, y pointing DOWN)
// where p is a point of the previous frame and q the same scene point in the current frame.
//     tx, ty    = b                     (analysis pixels)
//     rotation  = arg(a)   [radians, positive = clockwise on screen because y points down]
//     logScale  = ln|a|
#pragma once

#include <cstdint>
#include <vector>

namespace nsc_stab {

struct MotionParams {
  int maxLevels = 4;              // pyramid levels used by LK
  int windowRadius = 7;           // LK window is (2r+1)^2
  int maxIterations = 12;
  float epsilon = 0.03f;          // LK convergence threshold (pixels)
  int cellSize = 24;              // one corner candidate per cellSize x cellSize cell
  int borderMargin = 12;          // corners closer than this to the border are ignored
  float minEigenThreshold = 4.0f; // Shi-Tomasi / LK minimum eigenvalue per pixel (0..255 images)
  float minEigenFloor = 0.3f;     // lowest threshold the adaptive rule may fall back to
  float adaptiveEigenFraction = 0.05f;  // threshold = clamp(fraction * strongest corner, floor, minEigenThreshold)
  float forwardBackwardPx = 1.0f; // max forward-backward error
  int ransacIterations = 160;
  float inlierThresholdPx = 1.5f;
  int minInliers = 10;
  int weakFrameMinTracks = 24;    // fewer surviving tracks than this -> retry on a coarser level
  float maxAbsLogScale = 0.25f;   // reject absurd per-frame zoom hypotheses
  float maxAbsRotation = 0.6f;    // radians, per frame
};

struct FrameMotion {
  float tx = 0.f;
  float ty = 0.f;
  float rotation = 0.f;
  float logScale = 0.f;
  float quality = 0.f;  // inlier ratio in [0,1]; 0 means "estimation failed, motion is identity"
  int tracked = 0;      // points that survived the forward-backward check
  int inliers = 0;
};

// Area-average (sub-sampled) downscale of one plane into a tightly packed 8-bit buffer.
// `bytesPerSample` is 1 for 8-bit planes and 2 for 16-bit little-endian planes such as P010,
// where the 8 most significant bits are the high byte.
void DownscalePlane(const uint8_t* src, int srcWidth, int srcHeight, int rowStride,
                    int pixelStride, int bytesPerSample, uint8_t* dst, int dstWidth,
                    int dstHeight);

class MotionEstimator {
 public:
  MotionEstimator(int width, int height, const MotionParams& params = MotionParams());
  ~MotionEstimator();
  MotionEstimator(const MotionEstimator&) = delete;
  MotionEstimator& operator=(const MotionEstimator&) = delete;

  int width() const { return width_; }
  int height() const { return height_; }

  // `gray` is width*height tightly packed 8-bit luma. The first frame returns identity motion.
  FrameMotion AddFrame(const uint8_t* gray);

 private:
  struct Level {
    int w = 0;
    int h = 0;
    std::vector<float> img;
    std::vector<float> gx;
    std::vector<float> gy;
  };
  struct Pyramid {
    std::vector<Level> levels;
  };

  void BuildPyramid(const uint8_t* gray, Pyramid* out) const;
  // Returns the corner-strength threshold that was actually used for this frame. Low-texture
  // frames (sky, plain walls, night) lower it automatically instead of tracking nothing.
  // Corners are detected on pyramid `level` (coordinates are returned in level-0 pixels).
  float DetectCorners(const Pyramid& pyr, int level, std::vector<float>* xs,
                      std::vector<float>* ys) const;
  // LK stops at `bottomLevel`; the displacement is always returned in level-0 pixels.
  bool TrackPoint(const Pyramid& tmpl, const Pyramid& target, float px, float py, float* ox,
                  float* oy, float eigenThreshold, int bottomLevel) const;
  // Detect + forward-backward track on one pyramid level. Returns the surviving pairs.
  void TrackLevel(int level, std::vector<float>* px, std::vector<float>* py,
                  std::vector<float>* qx, std::vector<float>* qy) const;
  FrameMotion Solve(const std::vector<float>& px, const std::vector<float>& py,
                    const std::vector<float>& qx, const std::vector<float>& qy);

  int width_;
  int height_;
  MotionParams params_;
  int levels_;
  Pyramid prev_;
  Pyramid cur_;
  bool hasPrev_ = false;
  uint32_t rng_ = 0x9E3779B9u;
};

}  // namespace nsc_stab
