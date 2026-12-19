"""openWakeWord 특징 추출: WakeWordEngine.kt와 동일 파이프라인."""
import numpy as np
import onnxruntime as ort
from collections import deque

class WakeFeatures:
    def __init__(self, model_dir="models"):
        opts = ort.SessionOptions()
        opts.intra_op_num_threads = 2
        self.mel = ort.InferenceSession(f"{model_dir}/melspectrogram.onnx", opts, providers=["CPUExecutionProvider"])
        self.emb = ort.InferenceSession(f"{model_dir}/embedding_model.onnx", opts, providers=["CPUExecutionProvider"])

    def mel_frames(self, audio):
        """audio: float32 -1..1, 16kHz. 1280 프레임 단위, lookback 480. -> (T,32) 정규화됨
        openWakeWord 공식 규격대로 melspectrogram.onnx 에는 16-bit PCM 범위(float, ±32768)로 넣는다."""
        rows = []
        prev_tail = np.zeros(480, dtype=np.float32)
        for start in range(0, len(audio) - 1279, 1280):
            frame = audio[start:start+1280]
            inp = (np.concatenate([prev_tail, frame]) * 32768.0).astype(np.float32)
            prev_tail = frame[-480:]
            mel = self.mel.run(None, {self.mel.get_inputs()[0].name: inp.reshape(1, -1)})[0]
            mel = mel.reshape(-1, 32) / 10.0 + 2.0
            rows.extend(mel)
        return np.array(rows, dtype=np.float32)

    def embeddings(self, audio):
        """-> (T,96) 76 mel 프레임 윈도우, 8프레임(80ms) 간격"""
        mel = self.mel_frames(audio)
        embs = []
        for end in range(76, len(mel) + 1, 8):
            window = mel[end-76:end].reshape(1, 76, 32, 1)
            e = self.emb.run(None, {self.emb.get_inputs()[0].name: window})[0]
            embs.append(e.reshape(96))
        return np.array(embs, dtype=np.float32) if embs else np.zeros((0, 96), np.float32)

    def windows(self, audio):
        """-> (N,16,96) 분류기 입력 윈도우들"""
        emb = self.embeddings(audio)
        if len(emb) < 16:
            return np.zeros((0, 16, 96), np.float32)
        return np.stack([emb[i:i+16] for i in range(len(emb) - 15)])

def score_audio(cls_session, feats, audio):
    wins = feats.windows(audio)
    if len(wins) == 0:
        return np.array([])
    name = cls_session.get_inputs()[0].name
    return np.array([cls_session.run(None, {name: w.reshape(1, 16, 96)})[0].reshape(-1)[0] for w in wins])
