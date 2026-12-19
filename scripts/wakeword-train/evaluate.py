"""앱과 같은 계산(전처리, 5칸 평균, 말소리 문, 2.5초 쉬기)으로 호출어 모델들을 같은 시험지로 비교한다.

사용: [CLEAN=1] python evaluate.py <작업 폴더> 이름=모델.tflite ...
CLEAN=1 이면 소리를 모델에 넘기기 전에 잡소리를 지운다(sound.clean, dl/gtcrn_simple.onnx). 모임 녹음은 특징만 있어 빠진다.
시험지는 학습에 쓰지 않은 것뿐이다: F5·M5 목소리, 다른 회사 목소리(KSS), zeroth·FLEURS test, 모임 녹음, MUSAN 10%, 차 소음 뒤 100초.
"""
import glob
import json
import os
import sys
import zlib
from concurrent.futures import ProcessPoolExecutor

import numpy as np

import features as F
import sound as S

W = os.path.abspath(sys.argv[1])
F.W = W
VAD = os.path.join(os.path.dirname(__file__), "../../android/app/src/main/assets/wakeword/vad.tflite")
MODELS = dict(a.split("=", 1) for a in sys.argv[2:])
CLEAN = f"{W}/dl/gtcrn_simple.onnx" if os.environ.get("CLEAN") else None
CUTS = np.round(np.arange(0.5, 1.0, 0.01), 2)
CONDITIONS = ["깨끗", "차 소음 10dB", "차 소음 5dB", "차 소음 0dB", "전화 소리", "뭉갬 3kHz", "뭉갬 2kHz", "멀리+울림", "찌그러짐"]
if CLEAN:
    CONDITIONS = CONDITIONS[:4]
POSITIVE = {"자비스": "te_jarvis", "헤이 자비스": "te_hey", "hey jarvis(영어)": "te_hey_en", "자비스(다른 목소리)": "kss_jarvis", "헤이 자비스(다른 목소리)": "kss_hey"}


def stream(path, q):
    """30ms 마다 나온 점수의 5칸 평균."""
    from ai_edge_litert.interpreter import Interpreter

    it = Interpreter(model_path=path, num_threads=1)
    it.allocate_tensors()
    i, o = it.get_input_details()[0], it.get_output_details()[0]
    n = i["shape"][1]
    raw = np.zeros(len(q) // n)
    for k in range(len(raw)):
        it.set_tensor(i["index"], q[k * n : k * n + n].reshape(i["shape"]))
        it.invoke()
        raw[k] = it.get_tensor(o["index"]).ravel()[0]
    return np.convolve(raw, np.ones(5), "full")[: len(raw)] / 1275


def scores(feat, skip=0):
    q = np.clip((feat.astype(np.int32) * 256 + 333) // 666 - 128, -128, 127).astype(np.int8)
    gate = stream(VAD, q) > 0.5
    return {m: np.where(gate, stream(p, q), 0)[skip // 3 :] for m, p in MODELS.items()}


def feature(x):
    return S.features(S.clean(x, CLEAN) if CLEAN else x)


def spoil(x, how, rng):
    noise = rng.standard_normal(len(x)) * 12
    level = S.voice_level(x)
    if how.startswith("차 소음"):
        car = F.wav(f"{W}/noise/demand/TCAR/ch01.wav", 200, 100).astype(float)
        i = rng.integers(0, len(car) - len(x))
        return S.mix(x, car[i : i + len(x)], float(how.split()[-1][:-2]), level) + noise
    x = x + noise
    return {
        "깨끗": lambda: x, "전화 소리": lambda: S.telephone(x), "뭉갬 3kHz": lambda: S.lowpass(x, 3000), "뭉갬 2kHz": lambda: S.lowpass(x, 2000),
        "멀리+울림": lambda: S.reverb(x, rng, 0.35, -4) / 4, "찌그러짐": lambda: x * 25,
    }[how]()


def positive(job):
    name, how, seed, a = job
    rng = np.random.default_rng(seed)
    x = np.zeros(len(a) + 48000)
    x[32000 : 32000 + len(a)] = a / np.abs(a).max() * 6000
    return name, how, {m: float(v.max()) for m, v in scores(feature(spoil(x, how, rng)), 150).items()}


def negative(job):
    """(묶음 이름, 시간, 모델별 문턱마다 잘못 깨운 횟수)"""
    name, kind, arg = job
    kept = f"{W}/cleanfeat/{zlib.crc32(repr(job).encode()):08x}.npy"  # 지우는 데 오래 걸려 한 번만 한다
    if CLEAN and os.path.exists(kept):
        feats = [np.load(kept)]
    elif kind == "mmap":
        from mmap_ninja.ragged import RaggedMmap

        m = RaggedMmap(arg[0])
        feats = [np.asarray(m[arg[1]])]
        feats = [f if np.issubdtype(f.dtype, np.integer) else np.round(f / 0.0390625).astype(np.uint16) for f in feats]
    else:
        it = {"parquet": lambda: F.parquet_audio(*arg), "wav": lambda: (F.wav(p, start, 120) for p, start in arg), "clips": lambda: clips(arg)}.get(kind, list)()
        if kind == "long":
            it = (x for p in arg for x in F.long_audio(p))
        feats = [feature(np.concatenate([np.zeros(4800), x.astype(float)])) for x in it]
    feat = np.concatenate(feats)
    if CLEAN and not os.path.exists(kept):
        os.makedirs(os.path.dirname(kept), exist_ok=True)
        np.save(kept, feat)
    out = {}
    for m, v in scores(feat).items():
        out[m] = []
        for c in CUTS:
            n, last = 0, -999
            for k in np.flatnonzero(v >= c):
                if k - last >= 83:  # 앱은 한 번 깨우면 2.5초 쉰다
                    n, last = n + 1, k
            out[m].append(n)
    return name, len(feat) / 360000, out


def clips(paths):
    return [a for p in paths for a in np.load(p, allow_pickle=True)["audio"]]


def kss():
    """학습 목소리와 전혀 다른 회사의 한국어 목소리(시험 전용)."""
    path = f"{W}/clips/kss.npz"
    if not os.path.exists(path):
        import onnxruntime as ort
        from scipy.signal import resample_poly

        voice = ort.InferenceSession(f"{W}/dl/kss.onnx")
        conf = json.load(open(f"{W}/dl/kss.onnx.json"))
        ids = conf["phoneme_id_map"]
        made = {}
        # 이 목소리의 글자→소리 변환기가 없어 소리 기호를 바로 넣는다.
        for name, texts in (("kss_jarvis", ["tɕabisɯ", "tɕabisɯ!", "tɕabisɯ."]), ("kss_hey", ["hei dʑabisɯ", "hei dʑabisɯ!", "hei, tɕabisɯ"])):
            made[name] = np.empty(45, dtype=object)
            for i in range(45):
                seq = ids["^"] + ids["_"] + [n for c in texts[i % 3] for n in ids[c] + ids["_"]] + ids["$"]
                scales = np.array([0.5 + 0.15 * (i % 4), 0.8 + 0.1 * (i // 3 % 5), 0.8], np.float32)
                x = np.ravel(voice.run(None, {"input": np.array([seq], np.int64), "input_lengths": np.array([len(seq)], np.int64), "scales": scales})[0])
                x = resample_poly(x.astype(float), int(160 / (0.9 + 0.1 * (i % 3))), conf["audio"]["sample_rate"] // 100)
                made[name][i] = x / np.abs(x).max()
        np.savez(path, **made)
    d = np.load(path, allow_pickle=True)
    return {k: list(d[k]) for k in d.files}


if __name__ == "__main__":
    from mmap_ninja.ragged import RaggedMmap

    sets = {**{n: clips(sorted(glob.glob(f"{W}/clips/{n}-*.npz"))) for n in ("te_jarvis", "te_hey", "te_hey_en")}, **kss()}
    pos = [(label, c, i, a) for label, n in POSITIVE.items() for c in CONDITIONS for i, a in enumerate(sets[n])]
    neg = [("헷갈리는 말", "clips", sorted(glob.glob(f"{W}/clips/te_confuse-*.npz"))), ("일상 대화(만든 목소리)", "clips", sorted(glob.glob(f"{W}/clips/te_talk-*.npz")))]
    for f in ("zeroth_test", "fleurs_test"):
        neg += [("한국어 실제 말", "parquet", ([f"{f}.parquet"], k / 4, (k + 1) / 4)) for k in range(4)]
    tube = F.yodas(True)
    neg += [("한국어 유튜브", "long", tube[i::16]) for i in range(16) if tube[i::16]]
    for m in glob.glob(f"{W}/neg/dinner_party_eval/*/*_mmap") if not CLEAN else ():
        neg += [("여럿이 떠드는 모임", "mmap", (m, i)) for i in range(len(RaggedMmap(m)))]
    neg.append(("여러 장소 소음", "wav", [(p, 200) for p in sorted(glob.glob(f"{W}/noise/demand/*/ch01.wav"))]))  # 앞 200초는 학습에 썼다
    held = [(p, 0) for p in sorted(glob.glob(f"{W}/musan_x/musan/*/**/*.wav", recursive=True)) if F.held_out(p)]
    neg += [("음악·영어 말·소음", "wav", held[i::8]) for i in range(8) if held]

    P, N = {}, {}
    with ProcessPoolExecutor(int(os.environ.get("JOBS", "10"))) as ex:
        a, b = ex.map(negative, neg), ex.map(positive, pos, chunksize=12)
        for name, hours, out in a:
            t = N.setdefault(name, {"시간": 0.0, **{m: np.zeros(len(CUTS), int) for m in MODELS}})
            t["시간"] += hours
            for m in MODELS:
                t[m] += out[m]
        for name, how, best in b:
            for m in MODELS:
                P.setdefault((name, how), {}).setdefault(m, []).append(best[m])

    at = lambda c: int(np.argmin(np.abs(CUTS - c)))
    report = {}
    for m in MODELS:
        print(f"\n=== {m} ===")
        for c in (0.5, 0.7, 0.8, 0.9, 0.97):
            print(f"문턱 {c}: " + " · ".join(f"{n} {t[m][at(c)]}번/{t['시간']:.1f}시간" for n, t in N.items()))
        for label in POSITIVE:
            print(f"{label:16} " + " | ".join(f"{h} " + "/".join(f"{np.mean(np.array(P[label, h][m]) >= c) * 100:.0f}" for c in (0.5, 0.7, 0.9)) for h in CONDITIONS))
        report[m] = dict(
            cuts=CUTS.tolist(), false={n: dict(hours=t["시간"], count=t[m].tolist()) for n, t in N.items()},
            hit={f"{l}|{h}": [float(np.mean(np.array(P[l, h][m]) >= c)) for c in CUTS] for l in POSITIVE for h in CONDITIONS},
        )
    print("\n(알아들은 비율은 문턱 0.5/0.7/0.9 순서, %)")
    with open(f"{W}/report.json", "w") as f:
        json.dump(report, f, ensure_ascii=False)
