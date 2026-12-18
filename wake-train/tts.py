import numpy as np, glob, json
from piper import PiperVoice
from piper.config import SynthesisConfig

_voices = {}
def load_voices():
    for path in sorted(glob.glob("voices/*.onnx")):
        v = PiperVoice.load(path)
        nspk = v.config.num_speakers
        _voices[path] = (v, nspk)
        print(path, "speakers", nspk, "sr", v.config.sample_rate)
    return _voices

def synth(voice_path, text, speaker_id=None, length_scale=1.0, noise_scale=0.667, noise_w=0.8):
    v, nspk = _voices[voice_path]
    cfg = SynthesisConfig(speaker_id=speaker_id, length_scale=length_scale,
                          noise_scale=noise_scale, noise_w_scale=noise_w)
    chunks = []
    for chunk in v.synthesize(text, cfg):
        chunks.append(chunk.audio_float_array)
    audio = np.concatenate(chunks).astype(np.float32)
    sr = v.config.sample_rate
    if sr != 16000:
        n = int(len(audio) * 16000 / sr)
        audio = np.interp(np.linspace(0, len(audio), n), np.arange(len(audio)), audio).astype(np.float32)
    return audio
