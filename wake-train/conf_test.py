import numpy as np, onnxruntime as ort
from features import WakeFeatures, score_audio
import tts, gen_data
tts.load_voices(); feats=WakeFeatures()
cls=ort.InferenceSession("hey_mono.onnx",providers=["CPUExecutionProvider"])
for t in ["hey momo","hey mona","hey man","hey mom","hey google","hey jarvis","mono","hey"]:
    scores=[]
    for _ in range(8):
        clip,_,_=gen_data.make_clip(t,True)
        clip=np.concatenate([np.zeros(32000,np.float32),clip,np.zeros(32000,np.float32)])
        s=score_audio(cls,feats,clip); scores.append(float(s.max()))
    print(t, [round(x,2) for x in scores])
