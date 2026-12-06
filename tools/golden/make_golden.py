# Copyright (c) 2026 Joshua Almeida
"""Regenerate core/src/test/resources/golden.json from the Python reference.

Needs: pip install git+https://github.com/fitzyracing1/nexus-ai-sub-nano
Run:   python tools/golden/make_golden.py > core/src/test/resources/golden.json
"""
import json
import sys

import numpy as np
from subbit.codec import codebook, decode
from nexus_ai_sub_nano import model as mnist
from nexus_ai_sub_nano.ip import header, image, radio
from nexus_ai_sub_nano.ip.net import load_net, model_path

out = {}

# 1. Raw PCG64 output (SeedSequence entropy [1, 2, 3]).
bg = np.random.PCG64([1, 2, 3])
out["pcg64_u64_123"] = [str(int(v)) for v in bg.random_raw(6)]

# 2. Codebook normals (float32 ziggurat) for a few (seed, stage, block) triples.
cbs = []
for seed, stage, block in [(1587, 0, 32), (117, 0, 64), (407, 0, 256), (2, 0, 32), (1, 0, 8),
                           (123456789012, 0, 16)]:
    cb, _ = codebook(seed, stage, block, 12)
    cbs.append({"seed": seed, "stage": stage, "block": block,
                "first": [float(v) for v in cb.reshape(-1)[:16]],
                "last": [float(v) for v in cb.reshape(-1)[-8:]],
                "sum": float(cb.astype(np.float64).sum()),
                "abs_sum": float(np.abs(cb.astype(np.float64)).sum())})
out["codebooks"] = cbs

# 3. Decoded tensors and forward passes.
x_mnist = (np.arange(784) * 37 % 256).astype(np.float32).reshape(1, -1)
mn = {}
for s in ("0.53", "0.28", "0.09"):
    m = mnist.load(s)
    tensors = {}
    for name, code in m.codes.items():
        w = decode(code).astype(np.float64)
        tensors[name] = {"sum": float(w.sum()), "abs_sum": float(np.abs(w).sum()),
                         "first": [float(v) for v in w.reshape(-1)[:8]]}
    for name, b in m.others.items():
        tensors[name] = {"sum": float(b.astype(np.float64).sum()),
                         "first": [float(v) for v in b.reshape(-1)[:8]]}
    mn[s] = {"tensors": tensors, "logits": [float(v) for v in m.logits(x_mnist)[0]],
             "pred": int(m.predict(x_mnist)[0])}
out["mnist"] = {"input_rule": "x[i] = (i*37 % 256) / 255", "models": mn}

rng = np.random.default_rng(7)
ip = {}
cases = {
    "header": header.sample_eval(rng, 6, "erase", 1),
    "radio": radio.sample_eval(rng, 6, False, snr_db=6.0, nb_amp=0.8),
    "image": image.sample_eval(rng, 3, "blur 0.5, noise 0.10"),
}
for mode, case in cases.items():
    net = load_net(model_path(mode))
    lg = net.logits(case["X"])
    pred = (image.decode(lg) if mode == "image" else
            header.decode(lg) if mode == "header" else radio.decode(lg))
    entry = {"X": np.asarray(case["X"], np.float32).tolist(),
             "logits": np.asarray(lg, np.float32).tolist(),
             "pred": pred.astype(int).tolist(),
             "true": np.asarray(case["true"]).astype(int).tolist()}
    if mode == "header":
        entry["recv"] = case["recv"].astype(int).tolist()
        entry["erased"] = case["erased"].astype(int).tolist()
    if mode == "image":
        entry["img"] = np.asarray(case["img"], np.float32).tolist()
    ip[mode] = entry
out["ip"] = ip
# Clean rendered image for one IP, to check the Kotlin renderer.
out["render_192_168_1_20"] = image.render(np.array([[192, 168, 1, 20]], np.uint8))[0].tolist()

json.dump(out, sys.stdout)
