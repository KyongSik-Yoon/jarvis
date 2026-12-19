"""잡소리 지우개 GTCRN 의 학습된 숫자를 앱이 읽는 순서대로 한 줄로 뽑는다(android/…/cpp/micro_frontend/gtcrn.cpp 의 Load 순서).

사용: python export_gtcrn.py gtcrn_simple.onnx gtcrn.bin   (onnx 패키지 필요)
원본: https://github.com/Xiaobin-Rong/gtcrn/blob/main/stream/onnx_models/gtcrn_simple.onnx (MIT)
"""
import sys

import numpy as np
import onnx
from onnx import numpy_helper

graph = onnx.load(sys.argv[1]).graph
value = {i.name: numpy_helper.to_array(i) for i in graph.initializer}
value.update({n.output[0]: numpy_helper.to_array(n.attribute[0].t) for n in graph.node if n.op_type == "Constant"})
steps = []  # (종류, 숫자들)
for n in graph.node:
    if n.op_type in ("Conv", "ConvTranspose", "GRU", "BatchNormalization", "PRelu"):
        steps.append([n.op_type, [value[x] for x in n.input[1:] if x in value], {a.name: onnx.helper.get_attribute_value(a) for a in n.attribute}])
    elif n.op_type in ("MatMul", "Add", "Mul"):
        w = [value[x] for x in n.input if x in value and value[x].size > 1 and value[x].dtype == np.float32]
        if w:
            steps.append([n.op_type, w, {}])

out, at = [], 0


def take(kind):
    global at
    got = steps[at]
    assert got[0] == kind, (at, got[0], kind)
    at += 1
    return got


def put(*xs):
    out.extend(np.ascontiguousarray(x, np.float32).ravel() for x in xs)


def conv(up):
    """(나가는 채널, 들어오는 채널, 시간, 주파수) 로 맞추고 뒤따르는 정규화를 녹여 넣는다."""
    _, (w, b), at_ = take("ConvTranspose" if up else "Conv")
    if not up:
        return w, b
    g = at_["group"]
    w = np.concatenate([p.transpose(1, 0, 2, 3) for p in np.split(w, g)])
    _, (scale, bias, mean, var), more = take("BatchNormalization")
    k = scale / np.sqrt(var + more["epsilon"])
    return w * k[:, None, None, None], (b - mean) * k + bias


def gru():
    """방향마다 (입력, 문 3개) 로 눕힌다."""
    w, r, b = take("GRU")[1][:3]
    for d in range(w.shape[0]):
        yield w[d].T, r[d].T, *np.split(b[d], 2)


def linear():
    put(take("MatMul")[1][0], take("Add")[1][0])


def temporal(up):
    for _ in range(3):
        w, b = conv(up)
        put(w, b, take("PRelu")[1][0])
        w, b = conv(up)
        put(w[..., ::-1, ::-1] if up else w, b, take("PRelu")[1][0])
        put(*conv(up))
        for g in gru():
            put(*g)
        linear()


squeeze = take("MatMul")[1][0]
stretch = steps.pop()[1][0]
put(squeeze, stretch)
for _ in range(2):
    put(*conv(False), take("PRelu")[1][0])
temporal(False)
for _ in range(2):
    for rnns in (2, 2):  # 주파수끼리, 시간끼리
        for _ in range(rnns):
            for g in gru():
                put(*g)
        linear()
        put(take("Mul")[1][0], take("Add")[1][0])
temporal(True)
put(*conv(True), take("PRelu")[1][0])
put(*conv(True))
assert at == len(steps), (at, len(steps))
flat = np.concatenate(out)
flat.astype("<f4").tofile(sys.argv[2])
print(len(flat), "개")
