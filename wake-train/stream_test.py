import numpy as np, random, onnxruntime as ort
from features import WakeFeatures, score_audio
import tts, gen_data
rng = random.Random(999)
tts.load_voices()
feats = WakeFeatures()
cls = ort.InferenceSession("hey_mono.onnx", providers=["CPUExecutionProvider"])
print("input", [(i.name,i.shape) for i in cls.get_inputs()], "output", [(o.name,o.shape) for o in cls.get_outputs()])

def clip_max(text, holdout=True):
    clip, _, _ = gen_data.make_clip(text, holdout)
    # 실제 스트리밍처럼 앞뒤 연속 오디오(침묵) 패딩
    clip = np.concatenate([np.zeros(32000, np.float32), clip, np.zeros(32000, np.float32)])
    s = score_audio(cls, feats, clip)
    return float(s.max()) if len(s) else 0.0

for label, texts, n in [("hey mono (holdout speakers)", ["hey mono"], 60),
                        ("confusables", ["hey momo","hey mona","hey man","hey mom","hey google","hey jarvis","mono","hey"], 10),
                        ("sentences", ["what time is it","turn on the lights","good morning everyone","play some music please"], 10)]:
    scores = []
    for t in texts:
        scores += [clip_max(t) for _ in range(n)]
    scores = np.array(scores)
    print(label, "n", len(scores), "mean", round(scores.mean(),3),
          ">=0.5", int((scores>=0.5).sum()), "max", round(scores.max(),3))
# 노이즈 60초 스트리밍 오탐
nz = gen_data.noise(16000*60, 1) * 0.05
s = score_audio(cls, feats, nz.astype(np.float32))
print("pink noise 60s windows", len(s), "max", round(float(s.max()),4), ">=0.5", int((s>=0.5).sum()))
