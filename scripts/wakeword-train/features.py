"""학습용 특징을 만든다: 호출어·헷갈리는 말·한국어 실제 말·음악·소음을 여러 모양으로 망가뜨려 넣는다.

사용: python features.py <작업 폴더> [more|voice|me]   (clips/ noise/ musan_x/ dl/ 가 있어야 한다)
more 는 두 번째 학습에 더 넣는 아닌 말만 만든다: YODAS 한국어(yodas_x/), AMI 회의(dl/ami_*.parquet), zeroth 나머지.
voice 는 세 번째 학습용으로, 같은 말을 여러 사람·말투로 바꿔(sound.revoice) *_voice 에 만든다.
me 는 네 번째 학습용으로, me/*.wav(앱의 "마이크 소리 녹음"으로 호출어만 부른 실제 목소리)를 녹음마다 따로
pos_me_* / neg_me_* 에 만들고, 만든 목소리에 달리는 차 소음을 크게 섞은 *_drive 도 만든다. 녹음은 저장소에 넣지 않는다.
시험에 쓸 것(DEMAND 뒤 100초, MUSAN·YODAS 이름 해시 10%, zeroth·FLEURS test)은 여기서 절대 쓰지 않는다.
"""
import glob
import io
import os
import sys
import wave
import zlib
from concurrent.futures import ProcessPoolExecutor

import numpy as np
from scipy.signal import butter, resample_poly, sosfiltfilt

import sound as S

W = sys.argv[1] if len(sys.argv) > 1 else "."
OUT = os.path.join(W, "feat")
BANK = {}


def wav(path, start=0.0, sec=None):
    with wave.open(path) as w:
        w.setpos(min(w.getnframes(), int(start * S.SR)))
        n = w.getnframes() - w.tell()
        return np.frombuffer(w.readframes(n if sec is None else min(n, int(sec * S.SR))), np.int16)


def held_out(path):
    return zlib.crc32(os.path.basename(path).encode()) % 10 == 0


def musan(kind):
    return [p for p in sorted(glob.glob(f"{W}/musan_x/musan/{kind}/**/*.wav", recursive=True)) if not held_out(p)]


def parquet_audio(names, lo=0.0, hi=1.0):
    import pyarrow.parquet as pq
    import soundfile as sf

    for name in names:
        # 행 묶음이 하나뿐인 파일이 있어 줄 번호로 나눈다.
        f = pq.ParquetFile(f"{W}/dl/{name}")
        rows = f.metadata.num_rows
        first, last, at = int(rows * lo), int(rows * hi), 0
        for b in f.iter_batches(batch_size=32, columns=["audio"]):
            start, at = at, at + b.num_rows
            if at <= first:
                continue
            if start >= last:
                break
            for a in b.column(0).slice(max(0, first - start), min(at, last) - max(start, first)).to_pylist():
                x, sr = sf.read(io.BytesIO(a["bytes"]), dtype="float32", always_2d=True)
                x = x.mean(1)  # 스테레오가 섞인 자료가 있다
                if sr != S.SR:
                    x = resample_poly(x, S.SR, sr)
                yield (x * 32767).astype(np.int16)


def long_audio(path, limit=3600):
    """긴 녹음을 60초씩 16kHz 로 읽는다([limit]초까지)."""
    import soundfile as sf

    with sf.SoundFile(path) as f:
        for _ in range(limit // 60):
            x = f.read(60 * f.samplerate, dtype="float32", always_2d=True)
            if len(x) < f.samplerate:
                return
            x = x.mean(1)
            yield (np.clip(resample_poly(x, S.SR // 1000, f.samplerate // 1000) if f.samplerate != S.SR else x, -1, 1) * 32767).astype(np.int16)


def yodas(held):
    return [p for p in sorted(glob.glob(f"{W}/yodas_x/**/*.wav", recursive=True)) if held_out(p) == held]


def bank(rng_seed=0):
    """배경 소리 창고(일꾼마다 한 번만 읽는다)."""
    if BANK:
        return BANK
    rng = np.random.default_rng(rng_seed)
    BANK["car"] = [wav(p, 0, 200) for p in glob.glob(f"{W}/noise/demand/TCAR/ch01.wav")]
    BANK["place"] = [wav(p, 0, 200) for p in glob.glob(f"{W}/noise/demand/*/ch01.wav") if "TCAR" not in p]
    pick = lambda kind, n: [wav(p, 0, 40) for p in rng.permutation(musan(kind))[:n]]
    BANK["noise"], BANK["music"] = pick("noise", 250), pick("music", 120)
    BANK["talk"] = [x for _, x in zip(range(250), parquet_audio(["zeroth_tr0.parquet"], 0.0, 0.1))]
    return BANK


def background(rng, n, kinds=("car", "car", "place", "noise", "music", "music", "talk")):
    src = bank()[str(rng.choice(kinds))]
    out = np.zeros(0, np.float64)
    while len(out) < n:
        a = src[rng.integers(len(src))]
        i = rng.integers(0, max(1, len(a) - n))
        out = np.concatenate([out, a[i : i + n].astype(np.float64)])
    return out[:n] + rng.standard_normal(n)


def road(rng, n):
    """달리는 차 소음. 녹음이 하나뿐이라 빠르기(소리 높이)와 음색을 바꿔 여러 차·여러 속도처럼 쓴다."""
    src = bank()["car"][0]
    up = int(rng.integers(80, 126))
    m = n * 100 // up + 200
    i = rng.integers(0, len(src) - m)
    return S.tilt(resample_poly(src[i : i + m].astype(np.float64), up, 100)[:n], rng)


def spoil(x, rng, clean=0.12, drive=0.0):
    """마이크에 들어오기까지 생길 수 있는 일들을 무작위로 겪게 한다. [drive] 는 달리는 차 소음을 크게 섞을 확률."""
    level = S.voice_level(x)
    if rng.random() < drive:
        x = S.mix(x, road(rng, len(x)), rng.uniform(-3, 13), level)
        clean = 0.6
    if rng.random() > clean:
        if rng.random() < 0.4:
            x = S.tilt(x, rng)
        if rng.random() < 0.5:
            x = S.reverb(x, rng, rng.uniform(0.04, 0.45), rng.uniform(-5, 10))
        if rng.random() < 0.85:
            x = S.mix(x, background(rng, len(x)), rng.uniform(-4, 22), level)
        r = rng.random()
        if r < 0.15:
            x = S.telephone(x)
        elif r < 0.35:
            x = S.lowpass(x, np.exp(rng.uniform(np.log(1700), np.log(7000))))
        if rng.random() < 0.12:
            x = S.denoise(x, rng.uniform(2, 6))
    peak = np.exp(rng.uniform(np.log(250), np.log(32000))) * (rng.uniform(2, 8) if rng.random() < 0.08 else 1)
    return x * peak / (np.abs(x).max() + 1e-9) + rng.standard_normal(len(x)) * rng.uniform(1, 8)


def clip_job(job):
    """짧은 말 하나를 2.8초 창 끝쪽에 놓고 망가뜨린다."""
    out, files, times, split, seed, tail, drop, *voice = job
    drive = 1.0 if out.endswith("_drive") else 0.0
    voice = voice and voice[0]
    rng = np.random.default_rng(seed)
    specs = []
    for f in files:
        d = np.load(f, allow_pickle=True)
        for t, a in zip(d["text"], d["audio"]):
            if any(t.startswith(p) for p in drop):
                continue
            parts = S.voice_parts(a) if voice else None
            for _ in range(times):
                x = S.revoice(parts, rng) if voice else a.astype(np.float64)
                if rng.random() < 0.5:
                    x = resample_poly(x, int(rng.integers(92, 109)), 100)
                x = x[-int(2.4 * S.SR) :]
                end = int(rng.uniform(*tail) * S.SR)
                n = int(2.8 * S.SR)
                y = np.zeros(n)
                y[max(0, n - end - len(x)) : n - end] = x[-(n - end) :]
                if rng.random() < 0.25:  # 바로 앞에 다른 말이 이어져 있던 경우
                    gap = n - end - len(x) - int(rng.uniform(0.02, 0.4) * S.SR)
                    if gap > 4000:
                        y[:gap] += background(rng, gap, ("talk",)) * rng.uniform(0.3, 1.2)
                specs.append(S.features(spoil(y, rng, drive=drive))[-205:])
    return save(out, split, specs, seed)


def long_job(job):
    """긴 소리(실제 말·음악·소음)를 5초씩 자른다."""
    out, kind, args, split, seed, spoiled, *voice = job
    rng = np.random.default_rng(seed)
    if kind == "parquet":
        it = parquet_audio(*args)
    elif kind == "long":
        it = (x for p in args for x in long_audio(p, 600 if voice else 3600))
    else:
        it = (wav(p, s, 60) for p, s in args)
    specs = []
    for a in it:
        x = a.astype(np.float64)
        if len(x) < S.SR or np.abs(x).max() < 20:
            continue
        for i in range(0, max(1, len(x) - S.SR), 5 * S.SR):
            y = x[max(0, i - S.SR) : i + 5 * S.SR]
            if len(y) < 1.8 * S.SR:
                continue
            if voice:  # 다시 만든 소리 티만 듣고 호출어로 배우지 않게, 실제 말도 같은 길을 거친다
                y = S.revoice(S.voice_parts(y), rng)
            y = spoil(y, rng, drive=float(out.endswith("_drive"))) if rng.random() < spoiled else y * np.exp(rng.uniform(np.log(0.1), np.log(3)))
            specs.append(S.features(y)[40:])
    return save(out, split, [s for s in specs if len(s) >= 160], seed)


def calls(path):
    """호출어만 여러 번 부른 녹음에서 한 번 한 번의 시작·끝(초)을 찾는다."""
    x = wav(path, 0, 60).astype(np.float64)
    y = sosfiltfilt(butter(4, 200, "highpass", fs=S.SR, output="sos"), x)
    n = S.SR // 20
    r = np.array([S.rms(y[i : i + n]) for i in range(0, len(y) - n, n)])
    on, seg = r > max(min(np.percentile(r, 20) * 4, r.max() * 0.3), r.max() * 0.12), []
    for i in np.flatnonzero(on):
        if seg and i - seg[-1][1] <= 8:
            seg[-1][1] = i
        else:
            seg.append([i, i])
    return x, [(a * 0.05, (b + 1) * 0.05) for a, b in seg if b - a >= 6]


def me_job(job):
    """실제 목소리 녹음 하나로 정답과, 같은 목소리·같은 마이크인데 호출어가 아닌 오답을 만든다."""
    path, times, seed = job
    rng = np.random.default_rng(seed)
    x, seg = calls(path)
    name, n = os.path.basename(path)[:-4], int(2.8 * S.SR)
    pos, neg = [], []
    fade = np.linspace(0, 1, 320)

    def window(c, tail):
        c = c.copy()
        c[:320] *= fade
        c[-320:] *= fade[::-1]
        c = c[-int(2.4 * S.SR) :]
        end, y = int(rng.uniform(*tail) * S.SR), np.zeros(n)
        y[n - end - len(c) : n - end] = c
        return S.features(spoil(y, rng, clean=0.3, drive=0.5))[-205:]

    for a, b in seg:
        c = x[int(max(0, a - 0.08) * S.SR) : int((b + 0.22) * S.SR)]
        mid, parts = int((0.08 + 0.27) * S.SR), S.voice_parts(c)  # 헤이 | 자비스
        for k in range(times):
            v = S.revoice(parts, rng) if k % 3 == 0 else resample_poly(c, int(rng.integers(88, 115)), 100)
            pos.append(window(v, (0.0, 0.12)))
        for k in range(times // 3):  # 통째로 같은 목소리지만 호출어가 아닌 것
            hey, rest = c[:mid], c[mid:]
            half = len(rest) // 2
            v = [np.concatenate([hey, hey]), c[::-1], np.concatenate([rest[half:], hey]), np.concatenate([rest[half:], rest[:half]])][k % 4]
            neg.append(window(resample_poly(v, int(rng.integers(88, 115)), 100), (0.0, 0.4)))
    save(f"neg_me_{name}", "training", neg, seed)
    return save(f"pos_me_{name}", "training", pos, seed)


def me_jobs():
    js, seed = [], 12000
    for p in sorted(glob.glob(f"{W}/me/*.wav")):
        for _ in range(3):
            js.append((me_job, (p, 70, seed)))
            seed += 1
    for name, times, tail, dst in [("tr_jarvis", 5, (0.02, 0.22), "pos_jarvis_drive"), ("tr_hey", 5, (0.02, 0.22), "pos_hey_drive"), ("tr_confuse", 3, (0.0, 0.5), "neg_confuse_drive")]:
        for i, f in enumerate(sorted(glob.glob(f"{W}/clips/{name}-*.npz"))):
            js.append((clip_job, (dst, [f], times, "validation" if i % 12 == 5 else "training", seed, tail, (), False)))
            seed += 1
    files = yodas(False)
    for k in range(24):
        js.append((long_job, ("neg_korean_drive", "parquet", (["zeroth_tr0.parquet"], 0.1 + k * 0.0375, 0.1 + (k + 1) * 0.0375), "training", seed + k, 1.0)))
        js.append((long_job, ("neg_yodas_drive", "long", files[k:48:24], "training", seed + 50 + k, 1.0)))
    return js


def save(out, split, specs, seed):
    from mmap_ninja.ragged import RaggedMmap

    d = os.path.join(OUT, out, split)
    os.makedirs(d, exist_ok=True)
    RaggedMmap.from_lists(os.path.join(d, f"p{seed:05d}_mmap"), specs) if specs else None
    return out, split, len(specs), sum(len(s) for s in specs) / 360000


def jobs():
    js, seed = [], 100
    add = lambda f, *a: js.append((f, a))
    for name, times, tail, drop, dst in [
        ("tr_jarvis", 8, (0.02, 0.22), (), "pos_jarvis"), ("tr_hey", 8, (0.02, 0.22), (), "pos_hey"), ("tr_hey_en", 8, (0.02, 0.22), (), "pos_hey"),
        ("tr_confuse", 4, (0.0, 0.5), (), "neg_confuse"), ("tr_jarvis", 2, (0.0, 0.3), ("어", "야"), "neg_bare_jarvis"),
    ]:
        files = sorted(glob.glob(f"{W}/clips/{name}-*.npz"))
        for i, f in enumerate(files):
            split = "validation" if i % 12 == 5 else "training"
            js.append((clip_job, (dst, [f], times, split, seed, tail, drop)))
            seed += 1
    for name, parts in [("zeroth_tr0.parquet", 12), ("zeroth_tr2.parquet", 12), ("zeroth_tr4.parquet", 12), ("fleurs_train.parquet", 10)]:
        for k in range(parts):
            lo, hi = (0.1 + 0.9 * k / parts, 0.1 + 0.9 * (k + 1) / parts) if "tr0" in name else (k / parts, (k + 1) / parts)
            amb = name.startswith("zeroth_tr4") and k >= 11
            js.append((long_job, ("ambient" if amb else "neg_korean", "parquet", ([name], lo, hi), "validation_ambient" if amb else "training", seed, 0.0 if amb else 0.5)))
            seed += 1
    rng = np.random.default_rng(7)
    for kind, sec, dst in [("speech", 600, "neg_other_speech"), ("music", 240, "neg_nospeech"), ("noise", 60, "neg_nospeech")]:
        seg = [(p, s) for p in musan(kind) for s in range(0, sec, 60) if s * 32000 + 64000 < os.path.getsize(p)]
        seg = [seg[i] for i in rng.permutation(len(seg))[:900]]
        for i in range(0, len(seg), 60):
            amb = kind == "music" and i >= 840
            js.append((long_job, ("ambient" if amb else dst, "wav", seg[i : i + 60], "validation_ambient" if amb else "training", seed, 0.0 if amb else 0.4)))
            seed += 1
    seg = [(p, s) for p in glob.glob(f"{W}/noise/demand/*/ch01.wav") for s in (0, 60, 120)]
    js.append((long_job, ("neg_nospeech", "wav", seg, "training", seed, 0.2)))
    return js


def more_jobs():
    js, seed = [], 5000
    files = yodas(False)
    for i in range(48):
        if files[i::48]:
            js.append((long_job, ("neg_yodas", "long", files[i::48], "training", seed + i, 0.35)))
    for n, p in enumerate(sorted(glob.glob(f"{W}/dl/ami_*.parquet")) + sorted(glob.glob(f"{W}/dl/zeroth_tr[135].parquet"))):
        name = os.path.basename(p)
        for k in range(6):
            dst = "neg_meeting" if name.startswith("ami") else "neg_korean2"
            js.append((long_job, (dst, "parquet", ([name], k / 6, (k + 1) / 6), "training", seed + 100 + n * 6 + k, 0.3)))
    return js


def voice_jobs():
    js, seed = [], 9000
    for name, times, tail, drop, dst in [
        ("tr_jarvis", 8, (0.02, 0.22), (), "pos_jarvis_voice"), ("tr_hey", 8, (0.02, 0.22), (), "pos_hey_voice"),
        ("tr_hey_en", 8, (0.02, 0.22), (), "pos_hey_voice"), ("tr_confuse", 5, (0.0, 0.5), (), "neg_confuse_voice"),
    ]:
        for i, f in enumerate(sorted(glob.glob(f"{W}/clips/{name}-*.npz"))):
            js.append((clip_job, (dst, [f], times, "validation" if i % 12 == 5 else "training", seed, tail, drop, True)))
            seed += 1
    for k in range(24):
        js.append((long_job, ("neg_real_voice", "parquet", (["zeroth_tr2.parquet"], k / 48, (k + 1) / 48), "training", seed + k, 0.5, True)))
    files = yodas(False)[:72]
    for k in range(24):
        js.append((long_job, ("neg_real_voice", "long", files[k::24], "training", seed + 100 + k, 0.4, True)))
    return js


def run(j):
    return j[0](j[1])


if __name__ == "__main__":
    total = {}
    with ProcessPoolExecutor(int(os.environ.get("JOBS", "12"))) as ex:
        for out, split, n, hours in ex.map(run, {"more": more_jobs, "voice": voice_jobs, "me": me_jobs}.get(sys.argv[-1], jobs)()):
            a = total.setdefault((out, split), [0, 0.0])
            a[0] += n
            a[1] += hours
    for k, (n, h) in sorted(total.items()):
        print(f"{k[0]:18} {k[1]:19} {n:6}개 {h:5.1f}시간")
