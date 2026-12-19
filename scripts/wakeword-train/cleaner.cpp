// 앱의 지우개(android/…/micro_frontend/gtcrn.cpp)를 파이썬에서 그대로 부르는 다리. sound.clean 이 필요할 때 컴파일한다.
#include "gtcrn.h"

extern "C" int clean(const float* weights, long count, const short* in, long n, short* out) {
  SpeechCleaner cleaner;
  if (!cleaner.Load(weights, count)) return 0;
  for (long at = 0; at < n; at += SpeechCleaner::kMaxChunk) {
    const long left = n - at;
    cleaner.Process(in + at, static_cast<int>(left < SpeechCleaner::kMaxChunk ? left : SpeechCleaner::kMaxChunk), out + at);
  }
  return 1;
}
