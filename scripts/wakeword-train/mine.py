"""앞서 학습한 모델이 아닌 말에 잘못 반응한 순간만 모아 다음 학습의 neg_hard_* 로 만든다.

사용: python mine.py <작업 폴더> jarvis=모델.tflite hey=모델.tflite
"""
import glob
import os
import sys
from concurrent.futures import ProcessPoolExecutor

import numpy as np

import evaluate as E
import features as F

W = os.path.abspath(sys.argv[1])
F.W, F.OUT = W, f"{W}/feat"
SETS = ("neg_korean", "neg_korean2", "neg_other_speech", "neg_nospeech", "neg_yodas", "neg_meeting")


def job(a):
    from mmap_ninja.ragged import RaggedMmap

    seed, path = a
    m = RaggedMmap(path)
    feat = np.concatenate([np.asarray(m[i]) for i in range(len(m))])
    q = np.clip((feat.astype(np.int32) * 256 + 333) // 666 - 128, -128, 127).astype(np.int8)
    out = {}
    for name, model in E.MODELS.items():
        v, cut, last = E.stream(model, q), [], -99
        for k in np.flatnonzero(v >= 0.35):
            if k - last < 50:
                continue
            last = k
            top = (k + int(np.argmax(v[k : k + 20]))) * 3
            if top >= 230 and top + 15 <= len(feat):
                cut.append(feat[top - 215 : top + 15])  # 학습 때 끝나는 자리가 조금씩 달라진다
        F.save(f"neg_hard_{name}", "training", cut, seed)
        out[name] = len(cut)
    return out, len(feat) / 360000


if __name__ == "__main__":
    paths = [p for s in SETS for p in sorted(glob.glob(f"{W}/feat/{s}/training/*_mmap"))]
    with ProcessPoolExecutor(int(os.environ.get("JOBS", "12"))) as ex:
        R = list(ex.map(job, enumerate(paths)))
    print(f"{sum(h for _, h in R):.0f}시간에서", {n: sum(o[n] for o, _ in R) for n in E.MODELS}, "번 잘못 반응한 순간을 모음")
