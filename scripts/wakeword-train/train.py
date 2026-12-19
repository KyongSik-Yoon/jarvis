"""특징으로 호출어 모델 하나를 학습하고 앱에 넣을 수 있는 tflite 로 바꾼다.

사용: python train.py <작업 폴더> jarvis|hey [단계 수] [결과 이름] [말투 바꾼 자료의 몫 0~1] [실제 목소리 녹음 이름,이름…]
작업 폴더의 mww_src/ 에 github.com/kahrendt/microWakeWord 를 받아 둔다(설치본에는 audio 부분이 빠져 있다).
"""
import contextlib
import os
import subprocess
import sys

import yaml

W, NAME = os.path.abspath(sys.argv[1]), sys.argv[2]
STEPS = int(sys.argv[3]) if len(sys.argv) > 3 else 15000
RUN = sys.argv[4] if len(sys.argv) > 4 else NAME
VOICE = float(sys.argv[5]) if len(sys.argv) > 5 else 0.0
ME = sys.argv[6].split(",") if len(sys.argv) > 6 else []  # 여기 적지 않은 녹음은 시험용으로 남는다
F = os.path.join(W, "feat")


def feature(name, weight, truth, cut, penalty=1.0):
    return dict(features_dir=f"{F}/{name}", sampling_weight=weight, penalty_weight=penalty, truth=truth, truncation_strategy=cut, type="mmap")


# "헤이 자비스"에도 "자비스"가 들어 있으니 자비스 모델은 둘 다 정답으로 배운다.
positive = {"jarvis": [("pos_jarvis", 3.0), ("pos_hey", 1.5)], "hey": [("pos_hey", 4.0)]}[NAME]
features = []
for name, weight, truth in [(n, w, True) for n, w in positive] + [("neg_confuse", 4.0 + 2 * VOICE, False)]:
    features.append(feature(name, weight * (1 - VOICE), truth, "truncate_start"))
    if VOICE:
        features.append(feature(f"{name}_voice", weight * VOICE, truth, "truncate_start"))
if VOICE:
    features.append(feature("neg_real_voice", 6.0 * VOICE, False, "random"))
if NAME == "hey":
    features.append(feature("neg_bare_jarvis", 1.0, False, "truncate_start"))
features += [
    feature("neg_korean", 11.0, False, "random"), feature("neg_other_speech", 5.0, False, "random"),
    feature("neg_nospeech", 5.0, False, "random"), feature("ambient", 0.0, False, "split"),
]

# 두 번째 학습부터: 더 모은 말과, 앞 모델이 잘못 깬 순간들(mine.py).
for name, weight in (("neg_yodas", 9.0), ("neg_meeting", 6.0), ("neg_korean2", 4.0), (f"neg_hard_{NAME}", 7.0), (f"neg_hard_{NAME}2", 3.0 if ME else 7.0)):
    if os.path.isdir(f"{F}/{name}"):
        features.append(feature(name, weight, False, "random"))

if ME:
    for name in ME:
        features.append(feature(f"pos_me_{name}", 3.0 / len(ME), True, "truncate_start"))
        features.append(feature(f"neg_me_{name}", 1.5 / len(ME), False, "truncate_start"))
    features += [
        feature("pos_jarvis_drive", 1.2, True, "truncate_start"), feature("pos_hey_drive", 0.8, True, "truncate_start"),
        feature("neg_confuse_drive", 1.5, False, "truncate_start"),
        feature("neg_korean_drive", 2.0, False, "random"), feature("neg_yodas_drive", 2.0, False, "random"),
    ]

# 학습 도구가 마지막에 찾는 시험 묶음. 진짜 시험은 evaluate.py 가 한다.
for d in {f["features_dir"] for f in features}:
    for a, b in (("validation", "testing"), ("validation_ambient", "testing_ambient")):
        if os.path.isdir(f"{d}/{a}"):
            with contextlib.suppress(FileExistsError):  # 두 학습을 동시에 띄우면 서로 먼저 만든다
                os.symlink(a, f"{d}/{b}")

last = STEPS // 3
config = dict(
    window_step_ms=10, train_dir=f"{W}/models/{RUN}", features=features, training_steps=[STEPS - last, last], learning_rates=[0.001, 0.0002],
    positive_class_weight=[1], negative_class_weight=[20, 30], batch_size=128, time_mask_max_size=[5], time_mask_count=[1],
    freq_mask_max_size=[4], freq_mask_count=[1], eval_step_interval=500, clip_duration_ms=1500,
    target_minimization=0.9, minimization_metric=None, maximization_metric="average_viable_recall",
)
os.makedirs(f"{W}/models", exist_ok=True)
path = f"{W}/models/{RUN}.yaml"
with open(path, "w") as f:
    yaml.dump(config, f)

# 지금 앱에 든 hey_jarvis v2 와 같은 구조라 파일만 바꿔 끼울 수 있다.
sys.exit(subprocess.call([
    sys.executable, "-m", "microwakeword.model_train_eval", f"--training_config={path}", "--train", "1", "--restore_checkpoint", "1",
    "--test_tf_nonstreaming", "0", "--test_tflite_nonstreaming", "0", "--test_tflite_nonstreaming_quantized", "0", "--test_tflite_streaming", "0",
    "--test_tflite_streaming_quantized", "1", "--use_weights", "best_weights", "mixednet", "--pointwise_filters", "64,64,64,64",
    "--repeat_in_block", "1, 1, 1, 1", "--mixconv_kernel_sizes", "[5], [7,11], [9,15], [23]", "--residual_connection", "0,0,0,0",
    "--first_conv_filters", "32", "--first_conv_kernel_size", "5", "--stride", "3",
], env={**os.environ, "PYTHONPATH": f"{W}/mww_src"}))
