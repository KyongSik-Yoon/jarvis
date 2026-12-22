"""차 소리 시험이 읽는 숫자 소리를 만든다(Supertonic-3, 이 PC 안에서만 실행).

"하나"부터 "여덟"까지 정확히 0.5초마다 시작하는 48kHz 16비트 모노 WAV 하나를 쓴다.
사용: python -I make-call-path-count.py <나올 파일.wav>
"""
import sys
import wave

import numpy as np
from scipy.signal import resample_poly
from supertonic import TTS

RATE = 48_000
STEP = RATE // 2
ROOM = int(RATE * 0.44)  # 다음 숫자와 붙지 않게 한 숫자가 쓰는 가장 긴 길이
PEAK = 0.5
NUMBERS = ["하나", "둘", "셋", "넷", "다섯", "여섯", "일곱", "여덟"]

tts = TTS()
style = tts.get_voice_style("M1")
out = np.zeros(STEP * len(NUMBERS))
for i, word in enumerate(NUMBERS):
    for speed in np.arange(1.0, 2.01, 0.1):
        np.random.seed(7)
        wav, dur = tts.model([word + "."], style, 8, float(speed), "ko")
        x = np.asarray(wav[0]).ravel()[: int(np.ravel(dur)[0] * tts.sample_rate)].astype(np.float64)
        x = resample_poly(x, RATE, tts.sample_rate)
        level = np.convolve(np.abs(x), np.ones(240) / 240, "same")
        loud = np.flatnonzero(level > level.max() * 0.04)
        x = x[loud[0] : loud[-1] + 1]
        if len(x) <= ROOM:
            break
    else:
        sys.exit(f"{word}: 0.44초 안에 들어가지 않음 ({len(x) / RATE:.2f}초)")
    fade = RATE // 200
    x[:fade] *= np.linspace(0, 1, fade)
    x[-fade:] *= np.linspace(1, 0, fade)
    out[i * STEP : i * STEP + len(x)] = x / np.abs(x).max() * PEAK
    print(f"{word}: {i * 0.5:.1f}초에 시작, 길이 {len(x) / RATE:.2f}초, 빠르기 {speed:.1f}")

with wave.open(sys.argv[1], "wb") as w:
    w.setnchannels(1)
    w.setsampwidth(2)
    w.setframerate(RATE)
    w.writeframes((out * 32767).round().astype("<i2").tobytes())
