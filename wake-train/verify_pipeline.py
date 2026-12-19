"""실기기/녹음 파일로 hey mono 파이프라인 점수를 확인하는 도구.

사용 예:
  python3 wake-train/verify_pipeline.py --models /path/to/wake \
      --pcm recording_16k_mono_s16le.pcm [--cls hey_mono.onnx] [--scale int16|float01]

- --models: melspectrogram.onnx, embedding_model.onnx, hey_mono.onnx(또는 hey_jarvis_v0.1.onnx) 가 있는 디렉터리
- --pcm: 16kHz mono 16-bit little-endian PCM (ffmpeg 로 변환: ffmpeg -i in.m4a -ar 16000 -ac 1 -f s16le out.pcm)
- 출력: 프레임별 최고 점수, >=0.35 프레임 수 (Runtime WakeWordEngine.kt 와 동일한 알고리즘)
"""
import argparse
import os
import numpy as np
import onnxruntime as ort


def score(pcm16: np.ndarray, models: str, cls_name: str, scale: float):
    mel = ort.InferenceSession(os.path.join(models, "melspectrogram.onnx"), providers=["CPUExecutionProvider"])
    emb = ort.InferenceSession(os.path.join(models, "embedding_model.onnx"), providers=["CPUExecutionProvider"])
    cls = ort.InferenceSession(os.path.join(models, cls_name), providers=["CPUExecutionProvider"])
    audio = pcm16.astype(np.float32) * scale
    audio = np.concatenate([np.zeros(16000, np.float32), audio, np.zeros(16000, np.float32)])
    melbuf, embbuf = [], []
    prev = np.zeros(480, np.float32)
    out = []
    for st in range(0, len(audio) - 1279, 1280):
        frame = audio[st:st + 1280]
        inp = np.concatenate([prev, frame]).astype(np.float32)
        prev = frame[-480:]
        m = mel.run(None, {"input": inp.reshape(1, -1)})[0].reshape(-1, 32) / 10.0 + 2.0
        for row in m:
            melbuf.append(row)
        melbuf = melbuf[-76:]
        if len(melbuf) < 76:
            continue
        e = emb.run(None, {"input_1": np.array(melbuf, np.float32).reshape(1, 76, 32, 1)})[0].reshape(96)
        embbuf.append(e)
        embbuf = embbuf[-16:]
        if len(embbuf) < 16:
            continue
        x = np.array(embbuf, np.float32).reshape(1, 16, 96)
        out.append(float(cls.run(None, {cls.get_inputs()[0].name: x})[0].reshape(-1)[0]))
    return np.array(out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--models", required=True)
    ap.add_argument("--pcm", required=True)
    ap.add_argument("--cls", default="hey_mono.onnx")
    ap.add_argument("--scale", default="int16", choices=["int16", "float01"])
    a = ap.parse_args()
    pcm = np.fromfile(a.pcm, dtype="<i2")
    sc = 1.0 if a.scale == "int16" else 1.0 / 32768.0
    s = score(pcm, a.models, a.cls, sc)
    print(f"frames={len(s)} max={s.max():.4f} >=0.35: {(s >= 0.35).sum()} >=0.6: {(s >= 0.6).sum()}")
    # 상위 5개 프레임 시각(초)
    idx = np.argsort(s)[-5:][::-1]
    print("top frames (sec, score):", [(round((i * 1280) / 16000.0, 2), round(float(s[i]), 3)) for i in idx])


if __name__ == "__main__":
    main()
