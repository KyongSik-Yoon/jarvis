"""소리 망가뜨리기와 특징 뽑기. 학습(features.py)과 시험(evaluate.py)이 같이 쓴다."""
import ctypes
import os
import subprocess
import tempfile
import zlib

import numpy as np
from scipy.signal import butter, fftconvolve, istft, resample_poly, sosfilt, stft

SR = 16000
_VOICE = butter(4, [300, 3400], "band", fs=SR, output="sos")


def rms(x):
    return float(np.sqrt(np.mean(np.square(x)) + 1e-9))


def voice_level(x):
    """말이 나는 부분만의 크기(300~3400Hz)."""
    y = sosfilt(_VOICE, x)
    loud = np.abs(x) > 0.05 * np.abs(x).max()
    return rms(y[loud]) if loud.any() else rms(y)


def mix(speech, noise, snr, level=None):
    """사람 말 높이(300~3400Hz)를 기준으로 [snr] dB 가 되게 소음을 섞는다."""
    level = voice_level(speech) if level is None else level
    return speech + noise * level / 10 ** (snr / 20) / rms(sosfilt(_VOICE, noise))


def reverb(x, rng, rt, direct_db):
    n = max(16, int(SR * rt))
    h = rng.standard_normal(n) * np.exp(-6.9 * np.arange(n) / n)
    h *= 10 ** (-direct_db / 20) / np.sqrt((h**2).sum())
    h[0] = 1
    return fftconvolve(x, h)[: len(x)]


def lowpass(x, hz):
    return sosfilt(butter(8, min(hz, 7600), fs=SR, output="sos"), x)


def telephone(x):
    """통화처럼 4kHz 위가 통째로 사라진 소리."""
    return resample_poly(resample_poly(x, 1, 2), 2, 1)[: len(x)]


def denoise(x, over):
    """폰의 소음 지우개가 세게 걸린 소리(말도 조금 깎인다)."""
    _, _, z = stft(x, SR, nperseg=512)
    m = np.abs(z)
    g = np.maximum(1 - over * np.median(m, 1, keepdims=True) / np.maximum(m, 1e-6), 0.03)
    return istft(z * g, SR, nperseg=512)[1][: len(x)]


_CLEANER = []


def clean(x):
    """앱과 똑같은 지우개로 사람 말이 아닌 소리를 지운다(잡음 제거 모델 GTCRN, 32ms 늦게 나온다)."""
    if not _CLEANER:
        here = os.path.dirname(os.path.abspath(__file__))
        app = os.path.join(here, "../../android/app/src/main")
        src = [os.path.join(here, "cleaner.cpp"), f"{app}/cpp/micro_frontend/gtcrn.cpp"]
        key = zlib.crc32(b"".join(open(p, "rb").read() for p in [*src, src[1][:-3] + "h"]))
        lib = os.path.join(tempfile.gettempdir(), f"jarvis-cleaner-{os.getuid()}-{key:08x}.so")
        if not os.path.exists(lib):
            subprocess.run(["g++", "-std=c++17", "-O3", "-shared", "-fPIC", "-I", os.path.dirname(src[1]), "-o", f"{lib}.{os.getpid()}", *src], check=True)
            os.replace(f"{lib}.{os.getpid()}", lib)
        _CLEANER.extend([ctypes.CDLL(lib).clean, np.fromfile(f"{app}/assets/denoise/gtcrn.bin", "<f4")])
    run, weights = _CLEANER
    x = np.ascontiguousarray(np.clip(x, -32768, 32767), np.int16)
    y = np.zeros_like(x)
    at = lambda a: ctypes.c_void_p(a.ctypes.data)
    if not run(at(weights), ctypes.c_long(len(weights)), at(x), ctypes.c_long(len(x)), at(y)):
        raise ValueError("gtcrn.bin 이 gtcrn.cpp 와 맞지 않는다")
    return y.astype(np.float64)


def fit(x):
    """폰이 담을 수 있는 크기를 넘으면 전체를 줄인다. 차 소음은 저음이 아주 커서, 안 줄이면 실제보다 훨씬 심하게 깨진다."""
    return x / max(1.0, np.abs(x).max() / 30000)


def tilt(x, rng):
    f = np.fft.rfftfreq(len(x), 1 / SR)
    g = 10 ** (rng.uniform(-5, 5) * np.log2(np.maximum(f, 60) / 1000) / 20)
    return np.fft.irfft(np.fft.rfft(x) * g, len(x))


def features(pcm):
    """앱과 같은 전처리(10ms 마다 40칸, uint16)."""
    from pymicro_features import MicroFrontend

    fe, b, i, out = MicroFrontend(), np.clip(pcm, -32768, 32767).astype("<i2").tobytes(), 0, []
    while i + 320 <= len(b):
        r = fe.process_samples(b[i : i + 320])
        i += r.samples_read * 2
        if r.features:
            out.append(r.features)
    return np.round(np.asarray(out, np.float32) / 0.0390625).astype(np.uint16).reshape(-1, 40)


def voice_parts(x):
    """말을 높낮이·목통 모양·거친 정도로 나눈다(WORLD)."""
    import pyworld as pw

    x = np.ascontiguousarray(x, np.float64)
    f0, t = pw.dio(x, SR, f0_floor=70, f0_ceil=500)
    f0 = pw.stonemask(x, f0, t, SR)
    return f0, pw.cheaptrick(x, f0, t, SR), pw.d4c(x, f0, t, SR)


def revoice(parts, rng):
    """같은 말을 다른 사람·다른 말투처럼 다시 만든다.

    만든 목소리 몇 개로만 배우면 크게 부르거나 또렷하지 않은 실제 말을 놓친다. 높낮이, 목통 크기, 마디마다의 길이,
    모음이 세지고 ㅈ·ㅅ 이 묻히는 정도를 따로따로 바꾼다.
    """
    import pyworld as pw

    f0, sp, ap = parts
    n, bins = sp.shape
    rate = np.exp(np.interp(np.arange(n), np.linspace(0, n - 1, 5), rng.uniform(np.log(0.78), np.log(1.3), 5)))
    at = np.cumsum(rate)
    k = np.clip(np.searchsorted(at, np.arange(int(at[-1]))), 0, n - 1)
    f0, sp, ap = f0[k], sp[k], ap[k]
    on = f0 > 0
    if on.any():
        mid = np.median(f0[on])
        f0 = np.where(on, np.clip(mid * np.exp(rng.uniform(np.log(0.72), np.log(1.5))) * (np.maximum(f0, 1) / mid) ** rng.uniform(0.5, 1.7), 65, 600), 0)
    src = np.clip(np.arange(bins) / np.exp(rng.uniform(np.log(0.86), np.log(1.18))), 0, bins - 1)
    lo = src.astype(int)
    hi, w = np.minimum(lo + 1, bins - 1), src - lo
    sp = sp[:, lo] * (1 - w) + sp[:, hi] * w
    vowel = np.convolve(on.astype(float), np.ones(5) / 5, "same")[:, None]
    f = np.linspace(0, SR / 2, bins)
    bright = rng.uniform(-3, 12) * np.clip(np.log2(np.maximum(f, 1) / 600) / 1.5, 0, 1)[None]
    sp = sp * 10 ** ((vowel * bright - (1 - vowel) * rng.uniform(-3, 9)) / 10)
    return pw.synthesize(f0, np.ascontiguousarray(sp), np.ascontiguousarray(ap), SR)
