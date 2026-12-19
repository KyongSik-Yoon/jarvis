// 사람 말이 아닌 소리를 지우는 작은 모델 GTCRN 의 실시간판.
//
// 설계와 학습된 숫자: https://github.com/Xiaobin-Rong/gtcrn (MIT, Copyright (c) 2024 Rong Xiaobin).
// 한 조각(16ms)에 곱셈 40만 번뿐인 모델이라, 범용 실행기로 잘게 나뉜 연산 수백 개를 부르는 대신 직접 계산한다.
// 숫자 파일(gtcrn.bin)은 scripts/wakeword-train/export_gtcrn.py 가 만든다.
#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>

// 주파수 한 조각(257칸 복소수)을 받아 사람 말만 남긴 조각을 낸다.
class Gtcrn {
 public:
  static constexpr int kBins = 257;

  Gtcrn();
  ~Gtcrn();

  // 크기가 다르면 false.
  bool Load(const float* weights, size_t count);
  void Reset();
  void Process(const float* re, const float* im, float* out_re, float* out_im);

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};

// 16kHz 소리를 그대로 받아 지운 소리를 낸다. 나오는 소리는 [kDelay] 표본만큼 늦다.
class SpeechCleaner {
 public:
  static constexpr int kFrame = 512;
  static constexpr int kHop = 256;
  static constexpr int kDelay = kFrame;
  static constexpr int kMaxChunk = 4096;

  SpeechCleaner();

  bool Load(const float* weights, size_t count) { return model_.Load(weights, count); }
  void Reset();
  // [n] 표본을 받아 같은 수를 낸다(n <= kMaxChunk). in 과 out 은 같은 배열이어도 된다.
  void Process(const int16_t* in, int n, int16_t* out);

 private:
  void Hop();

  Gtcrn model_;
  float window_[kFrame];
  float input_[kFrame];
  float overlap_[kHop];
  float ready_[kMaxChunk + 2 * kHop];
  int filled_ = 0;
  int ready_count_ = 0;
};
