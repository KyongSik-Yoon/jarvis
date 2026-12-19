"""소리 망가뜨리기와 특징 뽑기. 학습(features.py)과 시험(evaluate.py)이 같이 쓴다."""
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
