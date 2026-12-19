#include "gtcrn.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>

namespace {

constexpr int kLow = 65;     // 그대로 두는 낮은 주파수 칸
constexpr int kHigh = 192;   // 귀처럼 묶어 줄이는 높은 주파수 칸
constexpr int kBands = 64;   // 묶은 뒤의 칸
constexpr int kF0 = kLow + kBands;  // 129
constexpr int kF1 = 65;
constexpr int kF2 = 33;
constexpr int kCh = 16;
constexpr int kHalf = kCh / 2;

struct Reader {
  const float* at;
  size_t left;
  bool ok = true;

  template <typename T>
  void Take(T& to) {
    constexpr size_t n = sizeof(T) / sizeof(float);
    if (left < n) {
      ok = false;
      return;
    }
    std::memcpy(&to, at, sizeof(T));
    at += n;
    left -= n;
  }
};

// e^x 의 빠른 근사(상대 오차 2e-7 안팎). 한 조각에 6천 번 넘게 불러서, 여러 개를 한꺼번에 계산할 수 있는 꼴로 쓴다.
inline float Exp(float x) {
  x = std::min(std::max(x, -87.0f), 88.0f) * 1.44269504f;
  const float whole = static_cast<float>(static_cast<int32_t>(x + (x < 0 ? -0.5f : 0.5f)));
  const float t = (x - whole) * 0.693147181f;
  const float part =
      1.0f + t * (1.0f + t * (0.5f + t * (1.66666667e-1f + t * (4.16666667e-2f + t * (8.33333333e-3f + t * 1.38888889e-3f)))));
  const int32_t bits = (static_cast<int32_t>(whole) + 127) << 23;
  float scale;
  std::memcpy(&scale, &bits, sizeof(scale));
  return part * scale;
}

inline float Sigmoid(float x) { return 1.0f / (1.0f + Exp(-x)); }

inline float Tanh(float x) { return 2.0f * Sigmoid(2.0f * x) - 1.0f; }

// 여러 줄짜리 배열을 한 줄로 이어 본다.
template <typename T, int A, int B>
inline T* Flat(T (&x)[A][B]) {
  return reinterpret_cast<T*>(&x);
}

inline void AddScaled(float* to, const float* from, float by, int n) {
  for (int i = 0; i < n; ++i) to[i] += by * from[i];
}

inline void PRelu(float* x, int n, float slope) {
  for (int i = 0; i < n; ++i) x[i] = x[i] < 0 ? x[i] * slope : x[i];
}

// y = x·w + b
template <int In, int Out>
struct Linear {
  float w[In][Out];
  float b[Out];

  void Run(const float* x, float* y) const {
    std::memcpy(y, b, sizeof(b));
    for (int i = 0; i < In; ++i) AddScaled(y, w[i], x[i], Out);
  }
};

// 이전 상태를 들고 다니는 층. 세 문(갱신·초기화·새 값)을 한 줄로 이어 계산한다.
template <int In, int Hidden>
struct Gru {
  float w[In][3 * Hidden];
  float r[Hidden][3 * Hidden];
  float wb[3 * Hidden];
  float rb[3 * Hidden];

  void Step(const float* x, float* h) const {
    float a[3 * Hidden], c[3 * Hidden];
    std::memcpy(a, wb, sizeof(a));
    std::memcpy(c, rb, sizeof(c));
    for (int i = 0; i < In; ++i) AddScaled(a, w[i], x[i], 3 * Hidden);
    for (int i = 0; i < Hidden; ++i) AddScaled(c, r[i], h[i], 3 * Hidden);
    float gate[2 * Hidden], fresh[Hidden];
    for (int i = 0; i < 2 * Hidden; ++i) gate[i] = Sigmoid(a[i] + c[i]);
    for (int i = 0; i < Hidden; ++i) fresh[i] = Tanh(a[2 * Hidden + i] + gate[Hidden + i] * c[2 * Hidden + i]);
    for (int i = 0; i < Hidden; ++i) h[i] = (1.0f - gate[i]) * fresh[i] + gate[i] * h[i];
  }
};

// 주파수 칸을 절반으로 줄이는 합성곱(폭 5, 두 칸씩).
template <int In, int Out, int Groups, int F>
struct Down {
  static constexpr int kOut = (F + 1) / 2;
  float w[Out][In / Groups][5];
  float b[Out];
  float slope;

  void Run(const float (*x)[F], float (*y)[kOut]) const {
    float even[In][kOut + 2] = {}, odd[In][kOut + 1] = {};
    for (int i = 0; i < In; ++i) {
      for (int f = 0; f < kOut; ++f) even[i][f + 1] = x[i][2 * f];
      for (int f = 0; f < kOut - 1; ++f) odd[i][f + 1] = x[i][2 * f + 1];
    }
    for (int o = 0; o < Out; ++o) {
      std::fill(y[o], y[o] + kOut, b[o]);
      const int first = o / (Out / Groups) * (In / Groups);
      for (int i = 0; i < In / Groups; ++i) {
        const float* k = w[o][i];
        const float *e = even[first + i], *d = odd[first + i];
        for (int f = 0; f < kOut; ++f) {
          y[o][f] += k[0] * e[f] + k[1] * d[f] + k[2] * e[f + 1] + k[4] * e[f + 2] + k[3] * d[f + 1];
        }
      }
      PRelu(y[o], kOut, slope);
    }
  }
};

// Down 의 반대: 칸을 두 배로 되돌린다.
template <int In, int Out, int Groups, int F>
struct Up {
  static constexpr int kOut = 2 * F - 1;
  float w[Out][In / Groups][5];
  float b[Out];

  void Run(const float (*x)[F], float (*y)[kOut]) const {
    float padded[In][F + 2] = {};
    for (int i = 0; i < In; ++i) std::memcpy(padded[i] + 1, x[i], sizeof(x[i]));
    for (int o = 0; o < Out; ++o) {
      float even[F], odd[F];
      std::fill(even, even + F, b[o]);
      std::fill(odd, odd + F, b[o]);
      const int first = o / (Out / Groups) * (In / Groups);
      for (int i = 0; i < In / Groups; ++i) {
        const float* k = w[o][i];
        const float* p = padded[first + i];
        for (int f = 0; f < F; ++f) {
          even[f] += k[0] * p[f + 2] + k[2] * p[f + 1] + k[4] * p[f];
          odd[f] += k[1] * p[f + 2] + k[3] * p[f + 1];
        }
      }
      for (int f = 0; f < F; ++f) y[o][2 * f] = even[f];
      for (int f = 0; f < F - 1; ++f) y[o][2 * f + 1] = odd[f];
    }
  }
};

// 앞 조각들을 함께 보는 층. 채널 절반만 계산하고 나머지 절반과 번갈아 섞는다.
struct Temporal {
  struct Weights {
    float p1[kCh][3 * kHalf];
    float p1b[kCh];
    float slope1;
    float depth[kCh][3][3];
    float depthb[kCh];
    float slope2;
    float p2[kHalf][kCh];
    float p2b[kHalf];
    Gru<kHalf, kCh> attention;
    Linear<kCh, kHalf> attention_out;
  } w;
  int gap;         // 몇 조각씩 건너뛰어 보는지
  float past[11][kCh][kF2 + 2];
  int at;
  float state[kCh];

  void Reset() {
    std::memset(past, 0, sizeof(past));
    std::memset(state, 0, sizeof(state));
    at = 0;
  }

  void Run(float (*x)[kF2]) {
    float near[kHalf][kF2 + 2] = {};
    for (int c = 0; c < kHalf; ++c) std::memcpy(near[c] + 1, x[c], sizeof(x[c]));

    const int length = 2 * gap + 1;
    auto& now = past[at];
    for (int o = 0; o < kCh; ++o) {
      float* y = now[o] + 1;
      std::fill(y, y + kF2, w.p1b[o]);
      for (int c = 0; c < kHalf; ++c) {
        const float* k = w.p1[o] + 3 * c;
        const float* n = near[c];
        for (int f = 0; f < kF2; ++f) y[f] += k[0] * n[f] + k[1] * n[f + 1] + k[2] * n[f + 2];
      }
      PRelu(y, kF2, w.slope1);
    }

    float deep[kCh][kF2];
    for (int o = 0; o < kCh; ++o) {
      std::fill(deep[o], deep[o] + kF2, w.depthb[o]);
      for (int t = 0; t < 3; ++t) {
        const float* p = past[(at + 1 + t * gap) % length][o];
        const float* k = w.depth[o][t];
        for (int f = 0; f < kF2; ++f) deep[o][f] += k[0] * p[f] + k[1] * p[f + 1] + k[2] * p[f + 2];
      }
      PRelu(deep[o], kF2, w.slope2);
    }
    at = (at + 1) % length;

    float made[kHalf][kF2], power[kHalf], weight[kHalf];
    for (int o = 0; o < kHalf; ++o) {
      std::fill(made[o], made[o] + kF2, w.p2b[o]);
      for (int c = 0; c < kCh; ++c) AddScaled(made[o], deep[c], w.p2[o][c], kF2);
      float sum = 0;
      for (int f = 0; f < kF2; ++f) sum += made[o][f] * made[o][f];
      power[o] = sum / kF2;
    }
    w.attention.Step(power, state);
    w.attention_out.Run(state, weight);

    float mixed[kCh][kF2];
    for (int c = 0; c < kHalf; ++c) {
      const float by = Sigmoid(weight[c]);
      for (int f = 0; f < kF2; ++f) mixed[2 * c][f] = made[c][f] * by;
      std::memcpy(mixed[2 * c + 1], x[kHalf + c], sizeof(mixed[0]));
    }
    std::memcpy(x, mixed, sizeof(mixed));
  }
};

struct Norm {
  float w[kF2][kCh];
  float b[kF2][kCh];

  // y += norm(x)
  void AddTo(const float (&x)[kF2][kCh], float (&y)[kF2][kCh]) const {
    constexpr int n = kF2 * kCh;
    const float *from = Flat(x), *scale = Flat(w), *shift = Flat(b);
    float* to = Flat(y);
    float mean = 0, var = 0;
    for (int i = 0; i < n; ++i) mean += from[i];
    mean /= n;
    for (int i = 0; i < n; ++i) var += (from[i] - mean) * (from[i] - mean);
    const float by = 1.0f / std::sqrt(var / n + 1e-8f);
    for (int i = 0; i < n; ++i) to[i] += (from[i] - mean) * by * scale[i] + shift[i];
  }
};

// 한 조각 안의 주파수끼리(앞뒤로), 그다음 시간끼리 이어 보는 층.
struct DualPath {
  struct Weights {
    Gru<kHalf, 4> across[2][2];  // [채널 절반][정방향, 역방향]
    Linear<kCh, kCh> across_out;
    Norm across_norm;
    Gru<kHalf, kHalf> along[2];
    Linear<kCh, kCh> along_out;
    Norm along_norm;
  } w;
  float state[kF2][kCh];

  void Reset() { std::memset(state, 0, sizeof(state)); }

  void Run(float (*x)[kF2]) {
    float v[kF2][kCh], y[kF2][kCh], z[kF2][kCh];
    for (int c = 0; c < kCh; ++c)
      for (int f = 0; f < kF2; ++f) v[f][c] = x[c][f];

    for (int half = 0; half < 2; ++half) {
      float h[4] = {};
      for (int f = 0; f < kF2; ++f) {
        w.across[half][0].Step(v[f] + half * kHalf, h);
        std::memcpy(y[f] + half * kHalf, h, sizeof(h));
      }
      std::memset(h, 0, sizeof(h));
      for (int f = kF2 - 1; f >= 0; --f) {
        w.across[half][1].Step(v[f] + half * kHalf, h);
        std::memcpy(y[f] + half * kHalf + 4, h, sizeof(h));
      }
    }
    for (int f = 0; f < kF2; ++f) w.across_out.Run(y[f], z[f]);
    w.across_norm.AddTo(z, v);

    for (int f = 0; f < kF2; ++f) {
      for (int half = 0; half < 2; ++half) w.along[half].Step(v[f] + half * kHalf, state[f] + half * kHalf);
      w.along_out.Run(state[f], z[f]);
    }
    w.along_norm.AddTo(z, v);

    for (int c = 0; c < kCh; ++c)
      for (int f = 0; f < kF2; ++f) x[c][f] = v[f][c];
  }
};

// 512칸 푸리에 변환(제자리).
struct Fourier {
  static constexpr int kN = SpeechCleaner::kFrame;
  std::complex<float> turn[kN / 2];
  int swap[kN];

  Fourier() {
    for (int i = 0; i < kN / 2; ++i) {
      const double a = -2.0 * M_PI * i / kN;
      turn[i] = {static_cast<float>(std::cos(a)), static_cast<float>(std::sin(a))};
    }
    for (int i = 0, j = 0; i < kN; ++i) {
      swap[i] = j;
      int bit = kN >> 1;
      for (; j & bit; bit >>= 1) j ^= bit;
      j |= bit;
    }
  }

  void Run(float* re, float* im) const {
    for (int i = 0; i < kN; ++i) {
      if (i < swap[i]) {
        std::swap(re[i], re[swap[i]]);
        std::swap(im[i], im[swap[i]]);
      }
    }
    for (int size = 2; size <= kN; size *= 2) {
      const int half = size / 2, step = kN / size;
      for (int start = 0; start < kN; start += size) {
        for (int k = 0; k < half; ++k) {
          const float tr = turn[k * step].real(), ti = turn[k * step].imag();
          const int a = start + k, b = a + half;
          const float r = re[b] * tr - im[b] * ti, i = re[b] * ti + im[b] * tr;
          re[b] = re[a] - r;
          im[b] = im[a] - i;
          re[a] += r;
          im[a] += i;
        }
      }
    }
  }
};

const Fourier& SharedFourier() {
  static const Fourier fourier;
  return fourier;
}

}  // namespace

struct Gtcrn::Impl {
  float squeeze[kHigh][kBands];
  float stretch[kBands][kHigh];
  int used[kBands][2];  // 묶은 칸마다 실제로 쓰는 주파수 범위. 표의 나머지는 0 이다.
  Down<9, kCh, 1, kF0> down0;
  Down<kCh, kCh, 2, kF1> down1;
  Temporal encode[3];
  DualPath dual[2];
  Temporal decode[3];
  Up<kCh, kCh, 2, kF2> up0;
  float up0_slope;
  Up<kCh, 2, 1, kF1> up1;
};

Gtcrn::Gtcrn() : impl_(new Impl()) {
  constexpr int kGaps[3] = {1, 2, 5};
  for (int i = 0; i < 3; ++i) {
    impl_->encode[i].gap = kGaps[i];
    impl_->decode[i].gap = kGaps[2 - i];
  }
  Reset();
}

Gtcrn::~Gtcrn() = default;

bool Gtcrn::Load(const float* weights, size_t count) {
  Reader r{weights, count};
  Impl& m = *impl_;
  r.Take(m.squeeze);
  r.Take(m.stretch);
  r.Take(m.down0);
  r.Take(m.down1);
  for (auto& t : m.encode) r.Take(t.w);
  for (auto& d : m.dual) r.Take(d.w);
  for (auto& t : m.decode) r.Take(t.w);
  r.Take(m.up0);
  r.Take(m.up0_slope);
  r.Take(m.up1);
  for (int b = 0; b < kBands; ++b) {
    int from = kHigh, to = 0;
    for (int f = 0; f < kHigh; ++f) {
      if (m.squeeze[f][b] != 0 || m.stretch[b][f] != 0) {
        from = std::min(from, f);
        to = f + 1;
      }
    }
    m.used[b][0] = std::min(from, to);
    m.used[b][1] = to;
  }
  Reset();
  return r.ok && r.left == 0;
}

void Gtcrn::Reset() {
  for (auto& t : impl_->encode) t.Reset();
  for (auto& t : impl_->decode) t.Reset();
  for (auto& d : impl_->dual) d.Reset();
}

void Gtcrn::Process(const float* re, const float* im, float* out_re, float* out_im) {
  Impl& m = *impl_;
  float size[kBins];
  for (int f = 0; f < kBins; ++f) size[f] = std::sqrt(re[f] * re[f] + im[f] * im[f] + 1e-12f);

  // 크기·실수·허수를 묶은 칸으로 줄이고, 칸마다 양옆을 함께 보게 늘어놓는다.
  float feat[9][kF0] = {};
  const float* parts[3] = {size, re, im};
  for (int c = 0; c < 3; ++c) {
    float bands[kF0] = {};
    std::memcpy(bands, parts[c], kLow * sizeof(float));
    for (int b = 0; b < kBands; ++b)
      for (int f = m.used[b][0]; f < m.used[b][1]; ++f) bands[kLow + b] += m.squeeze[f][b] * parts[c][kLow + f];
    std::memcpy(feat[3 * c] + 1, bands, (kF0 - 1) * sizeof(float));
    std::memcpy(feat[3 * c + 1], bands, kF0 * sizeof(float));
    std::memcpy(feat[3 * c + 2], bands + 1, (kF0 - 1) * sizeof(float));
  }

  float a[kCh][kF1], x[kCh][kF2], kept[4][kCh][kF2];
  m.down0.Run(feat, a);
  m.down1.Run(a, x);
  std::memcpy(kept[0], x, sizeof(x));
  for (int i = 0; i < 3; ++i) {
    m.encode[i].Run(x);
    std::memcpy(kept[i + 1], x, sizeof(x));
  }
  for (auto& d : m.dual) d.Run(x);
  for (int i = 0; i < 3; ++i) {
    AddScaled(Flat(x), Flat(kept[3 - i]), 1.0f, kCh * kF2);
    m.decode[i].Run(x);
  }
  AddScaled(Flat(x), Flat(kept[0]), 1.0f, kCh * kF2);

  float b[kCh][kF1], mask[2][kF0];
  m.up0.Run(x, b);
  PRelu(Flat(b), kCh * kF1, m.up0_slope);
  AddScaled(Flat(b), Flat(a), 1.0f, kCh * kF1);
  m.up1.Run(b, mask);

  float full[2][kBins] = {};
  for (int c = 0; c < 2; ++c) {
    for (int f = 0; f < kF0; ++f) mask[c][f] = Tanh(mask[c][f]);
    std::memcpy(full[c], mask[c], kLow * sizeof(float));
    for (int b = 0; b < kBands; ++b)
      for (int f = m.used[b][0]; f < m.used[b][1]; ++f) full[c][kLow + f] += m.stretch[b][f] * mask[c][kLow + b];
  }
  for (int f = 0; f < kBins; ++f) {
    const float r = re[f], i = im[f];
    out_re[f] = r * full[0][f] - i * full[1][f];
    out_im[f] = i * full[0][f] + r * full[1][f];
  }
}

SpeechCleaner::SpeechCleaner() {
  for (int i = 0; i < kFrame; ++i) {
    window_[i] = static_cast<float>(std::sqrt(0.5 - 0.5 * std::cos(2.0 * M_PI * i / kFrame)));
  }
  Reset();
}

void SpeechCleaner::Reset() {
  model_.Reset();
  std::memset(input_, 0, sizeof(input_));
  std::memset(overlap_, 0, sizeof(overlap_));
  std::memset(ready_, 0, sizeof(ready_));
  filled_ = 0;
  ready_count_ = kHop;  // 받은 만큼 바로 내주려고 한 걸음 먼저 채워 둔다.
}

void SpeechCleaner::Process(const int16_t* in, int n, int16_t* out) {
  for (int i = 0; i < n; ++i) {
    input_[kFrame - kHop + filled_++] = in[i] / 32768.0f;
    if (filled_ == kHop) Hop();
  }
  for (int i = 0; i < n; ++i) {
    out[i] = static_cast<int16_t>(std::lrint(std::clamp(ready_[i] * 32768.0f, -32768.0f, 32767.0f)));
  }
  ready_count_ -= n;
  std::memmove(ready_, ready_ + n, ready_count_ * sizeof(float));
}

void SpeechCleaner::Hop() {
  constexpr int kBins = Gtcrn::kBins;
  const Fourier& fourier = SharedFourier();
  float re[kFrame], im[kFrame] = {};
  for (int i = 0; i < kFrame; ++i) re[i] = input_[i] * window_[i];
  fourier.Run(re, im);

  float clean_re[kBins], clean_im[kBins];
  model_.Process(re, im, clean_re, clean_im);

  // 되돌리기: 켤레로 뒤집어 같은 변환을 한 번 더 쓴다.
  for (int f = 0; f < kBins; ++f) {
    re[f] = clean_re[f];
    im[f] = -clean_im[f];
  }
  im[0] = im[kBins - 1] = 0;
  for (int f = kBins; f < kFrame; ++f) {
    re[f] = clean_re[kFrame - f];
    im[f] = clean_im[kFrame - f];
  }
  fourier.Run(re, im);

  for (int i = 0; i < kHop; ++i) {
    ready_[ready_count_ + i] = overlap_[i] + re[i] * window_[i] / kFrame;
    overlap_[i] = re[kHop + i] * window_[kHop + i] / kFrame;
  }
  ready_count_ += kHop;
  std::memmove(input_, input_ + kHop, (kFrame - kHop) * sizeof(float));
  filled_ = 0;
}
