"""한국어 호출어 학습·시험용 목소리를 만든다(Supertonic-3, 이 PC 안에서만 실행).

학습은 목소리 8개와 그 섞음, 시험은 학습에 한 번도 안 쓴 F5·M5 로 나눈다.
사용: python -I synth.py <작업 폴더>
"""
import os
import sys
from concurrent.futures import ProcessPoolExecutor

import numpy as np
from scipy.signal import resample_poly

OUT = os.path.join(sys.argv[1], "clips")
TRAIN = ["F1", "F2", "F3", "F4", "M1", "M2", "M3", "M4"]
HELD = ["F5", "M5"]

JARVIS = ["자비스", "자비스!", "자비스?", "자비스.", "자비스~", "쟈비스", "자비쓰", "어, 자비스", "야, 자비스"]
HEY = ["헤이 자비스", "헤이 자비스!", "헤이 자비스.", "헤이, 자비스", "헤이자비스", "헤이 자비스?", "헤이 쟈비스", "헤이 자비쓰", "해이 자비스"]
HEY_EN = ["hey jarvis", "hey, jarvis!", "hey jarvis."]

# 소리가 비슷해 헷갈리기 쉬운 말. 낱말만, 그리고 문장 속에서 모두 만든다.
CONFUSE = """자비|자비로|자비를 베풀어|자비심|자비스럽다|자비 부담|자비로 냈어|사비로|사비스|서비스|서비스요|서비스 센터|셀프 서비스|배달 서비스|차비|차비 써|차비 있어?
자리 비었어|자리 비켜|자, 비슷해|자 비스듬히|자 빗어|자비 쓰지 마|잡아 줘|잡았어|잡이|재미있어|재비|제비|제비 세 마리|제 비서|제 비서요|가비지|아비스|데이비스|트래비스|엘비스|클로비스|캐비스|케이비에스
자기야|자기 전에|자바|자바 스크립트|자바 서비스|자동이스|잡스|잡지|자백|자비에르|쟤 비싸|쟤 비서야|다 비슷해|차 비슷하네|사비|나비|나비스|라비스|마비|마비됐어|하비스|가비스|바비스|파비스|자비수|자미스|자디스|자시스|자이스|자리스|자피스|저 비스듬한|오피스|바이러스
헤이|헤이 친구|헤이 시리|헤이 구글|하이 빅스비|오케이 구글|헤이 자기야|헤이 잠깐만|헤이 저기|해 지면|에이 설마|에이 자|헤이 서비스|헤이 자비|헤이 재미있네|헤이 잡아|해외 자비|해외 서비스|케이 서비스|에이 서비스|애프터 서비스|데이 서비스""".replace("\n", "|").split("|")
FRAMES = ["{}", "{}", "{}", "그거 {} 아니야?", "아니 {} 그게 말이지", "{} 라고 했잖아", "내가 {} 했는데 어때?", "오늘 {} 얘기 들었어?"]

# 일상 대화. 호출어는 없다.
TALK = """밥은 먹었어? 안 먹었으면 들어올 때 뭐 좀 사 와.|주차 어디에 했어? 지하 이 층이었나?|애들 학원 끝날 시간 다 됐는데 누가 데리러 가?|이번 달 카드값이 왜 이렇게 많이 나왔지?|저 앞차 왜 저렇게 천천히 가냐, 답답하게.|내일 아침에 일찍 나가야 되니까 알람 좀 맞춰 놔.|그 식당 맛있다던데 줄 서야 된대.|서비스 센터에 전화했더니 한 시간을 기다리래.|자, 비밀번호 뭐였지? 자꾸 까먹네.|뜨거워, 조심해! 거기 만지지 마.|가방 챙겼지? 물통도 넣었어?|아까 말한 거 다시 한번만 얘기해 줘.|고속도로 막히니까 국도로 가자.|이거 자바로 짠 거야, 아니면 코틀린이야?|커피 한 잔 하고 가자. 저기 휴게소 있네.|엄마, 나 오늘 시험 잘 봤어!|에이, 설마 그 사람이 그랬겠어?|배포는 내일 오전에 하고 오늘은 테스트만 돌려 보죠.|창문 좀 열어 줘, 너무 덥다.|라디오 소리 좀 줄여 봐, 안 들려.|해외 여행 가려면 여권부터 만들어야지.|제비뽑기로 정하자, 그게 제일 공평해.|택배 왔다는데 경비실에 맡겨 달라고 했어.|요즘 물가가 너무 비싸서 장보기가 무서워.""".split("|")


def worker(job):
    name, texts, voices, n, seed, lang = job
    path = os.path.join(OUT, f"{name}-{seed:04d}.npz")
    if os.path.exists(path):  # 끊겨도 이어서 만든다.
        return name, 0, 0.0
    from supertonic import TTS

    rng = np.random.default_rng(seed)
    np.random.seed(seed)
    tts = TTS(intra_op_num_threads=1, inter_op_num_threads=1)
    base = [tts.get_voice_style(v) for v in voices]
    kind = type(base[0])
    out, left = [], n
    while left > 0:
        bs = min(16 if len(max(texts, key=len)) < 25 else 6, left)
        picks = [texts[(seed * 40 + n - left + i) % len(texts)] for i in range(bs)]
        w = rng.dirichlet(np.full(len(base), 0.25), size=bs).astype(np.float32)
        ttl = np.concatenate([sum(a * b.ttl for a, b in zip(r, base)) for r in w])
        dp = np.concatenate([sum(a * b.dp for a, b in zip(r, base)) for r in w])
        wav, dur = tts.model(picks, kind(ttl, dp), 4, float(rng.uniform(0.85, 1.35)), lang)
        for t, x, d in zip(picks, wav, np.ravel(dur)):
            x = np.asarray(x).ravel()[: int(d * tts.sample_rate)].astype(np.float64)
            # 44.1k → 16k 에 살짝 다른 비율을 섞어 목통 길이(성별·나이)를 흩는다.
            up = int(round(160 / rng.uniform(0.87, 1.15)))
            x = resample_poly(x, up, 441)
            peak = np.abs(x).max()
            if peak < 1e-3:
                continue
            x /= peak
            idx = np.flatnonzero(np.abs(x) > 0.03)
            x = x[max(0, idx[0] - 320) : idx[-1] + 480]
            out.append((t, (x * 32000).astype(np.int16)))
        left -= bs
    arr = np.empty(len(out), dtype=object)
    arr[:] = [a for _, a in out]
    np.savez(path + ".tmp.npz", text=np.array([t for t, _ in out]), audio=arr)
    os.replace(path + ".tmp.npz", path)
    return name, len(out), sum(len(a) for a in arr) / 16000


def plan():
    neg = [f.format(c) for c in CONFUSE for f in FRAMES]
    sets = [
        ("te_jarvis", ["자비스", "자비스!", "자비스?"], HELD, 160, "ko"), ("te_hey", ["헤이 자비스", "헤이 자비스!", "헤이, 자비스"], HELD, 160, "ko"),
        ("te_hey_en", HEY_EN, HELD, 80, "en"), ("te_confuse", CONFUSE, HELD, 2 * len(CONFUSE), "ko"), ("te_talk", TALK, HELD, 4 * len(TALK), "ko"),
        ("tr_jarvis", JARVIS, TRAIN, 2400, "ko"), ("tr_hey", HEY, TRAIN, 2400, "ko"), ("tr_hey_en", HEY_EN, TRAIN, 320, "en"),
        ("tr_confuse", neg, TRAIN, 4000, "ko"),
    ]
    jobs, seed = [], 1
    for name, texts, voices, n, lang in sets:
        step = 40
        for i in range(0, n, step):
            jobs.append((name, texts, voices, min(step, n - i), seed, lang))
            seed += 1
    return jobs


if __name__ == "__main__":
    os.makedirs(OUT, exist_ok=True)
    with ProcessPoolExecutor(int(os.environ.get("JOBS", "8"))) as ex:
        for i, (name, n, sec) in enumerate(ex.map(worker, plan())):
            print(i, name, n, f"{sec:.0f}s", flush=True)
