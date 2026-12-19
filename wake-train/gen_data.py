"""hey mono 합성 데이터셋 생성 + 임베딩 윈도우 추출."""
import numpy as np, random, time, json
import onnxruntime as ort
import tts

rng = random.Random(42)
np_rng = np.random.default_rng(42)

opts = ort.SessionOptions(); opts.intra_op_num_threads = 1
mel_sess = ort.InferenceSession("models/melspectrogram.onnx", opts, providers=["CPUExecutionProvider"])
emb_sess = ort.InferenceSession("models/embedding_model.onnx", opts, providers=["CPUExecutionProvider"])
MEL_IN = mel_sess.get_inputs()[0].name
EMB_IN = emb_sess.get_inputs()[0].name

def embeddings_batch(audio):
    """audio float32 16k -> (T,96) 임베딩 (80ms 간격)"""
    frames = []
    prev_tail = np.zeros(480, np.float32)
    for start in range(0, len(audio) - 1279, 1280):
        frame = audio[start:start+1280]
        # openWakeWord 공식 규격: melspectrogram.onnx 에는 16-bit PCM 범위(float, ±32768)로 넣는다.
        frames.append((np.concatenate([prev_tail, frame]) * 32768.0).astype(np.float32))
        prev_tail = frame[-480:]
    if not frames:
        return np.zeros((0, 96), np.float32)
    # 주의: melspectrogram.onnx는 배치 크기에 따라 결과가 달라진다.
    # 실제 기기(WakeWordEngine)는 프레임 단위 추론이라 여기서도 1개씩 돌린다.
    mel_rows = []
    for f in frames:
        m = mel_sess.run(None, {MEL_IN: f.reshape(1, -1).astype(np.float32)})[0]
        mel_rows.append(m.reshape(-1, 32) / 10.0 + 2.0)
    mel = np.concatenate(mel_rows)
    if len(mel) < 76:
        return np.zeros((0, 96), np.float32)
    windows = np.stack([mel[e-76:e] for e in range(76, len(mel) + 1, 8)]).reshape(-1, 76, 32, 1)
    embs = []
    for i in range(0, len(windows), 256):
        embs.append(emb_sess.run(None, {EMB_IN: windows[i:i+256].astype(np.float32)})[0].reshape(-1, 96))
    return np.concatenate(embs).astype(np.float32)

def windows_from_emb(emb):
    if len(emb) < 16:
        return np.zeros((0, 16, 96), np.float32)
    return np.stack([emb[i:i+16] for i in range(len(emb) - 15)])

def noise(n, kind):
    if kind == 0:  # white
        x = np_rng.standard_normal(n)
    elif kind == 1:  # pink-ish (누적 후 고역 감쇠)
        x = np.cumsum(np_rng.standard_normal(n)); x = x - np.convolve(x, np.ones(2000)/2000, mode="same")
    else:  # brown-ish
        x = np.cumsum(np_rng.standard_normal(n) * 0.02)
    x = x / (np.abs(x).max() + 1e-9)
    return x.astype(np.float32)

def augment(audio):
    a = audio.copy()
    # 속도/피치 섭동 (리샘플)
    if rng.random() < 0.7:
        factor = rng.uniform(0.88, 1.12)
        n = int(len(a) / factor)
        a = np.interp(np.linspace(0, len(a), n), np.arange(len(a)), a).astype(np.float32)
    # 게인
    a = a * rng.uniform(0.25, 1.0)
    # 노이즈 믹스
    if rng.random() < 0.75:
        snr_db = rng.uniform(3, 25)
        nz = noise(len(a), rng.randrange(3))
        sig_p = np.mean(a**2) + 1e-12
        nz_p = np.mean(nz**2) + 1e-12
        a = a + nz * np.sqrt(sig_p / nz_p / (10 ** (snr_db / 10)))
    # 에코
    if rng.random() < 0.3:
        delay = rng.randrange(800, 4000)
        echo = np.zeros_like(a); echo[delay:] = a[:-delay] * rng.uniform(0.1, 0.35)
        a = a + echo
    return np.clip(a, -1, 1).astype(np.float32)

VOICES = [
    ("voices/en_US-libritts_r-medium.onnx", 904, 0.62),
    ("voices/en_US-arctic-medium.onnx", 18, 0.10),
    ("voices/en_US-lessac-medium.onnx", 1, 0.07),
    ("voices/en_GB-alan-medium.onnx", 1, 0.07),
    ("voices/en_US-amy-medium.onnx", 1, 0.07),
    ("voices/en_US-ryan-high.onnx", 1, 0.07),
]
def pick_voice(holdout=False):
    r = rng.random(); acc = 0
    for path, nspk, w in VOICES:
        acc += w
        if r <= acc:
            if nspk > 100:
                # 화자 분리: id % 10 == 9 는 검증용
                while True:
                    sid = rng.randrange(nspk)
                    if (sid % 10 == 9) == holdout:
                        break
            else:
                sid = rng.randrange(nspk) if nspk > 1 else None
            return path, sid
    return VOICES[0][0], rng.randrange(904)

def synth_clip(text, holdout=False):
    path, sid = pick_voice(holdout)
    return tts.synth(path, text, speaker_id=sid,
                     length_scale=rng.uniform(0.8, 1.3),
                     noise_scale=rng.uniform(0.4, 0.9),
                     noise_w=rng.uniform(0.6, 1.0))

POS_TEXTS = ["hey mono", "hey mono", "hey mono", "Hey, mono!", "hey mono.", "hey mono?"]
NEG_TEXTS = [
    "hey momo", "hey mona", "hey man", "hey mom", "hey morrow", "hey mow no",
    "hey google", "hey siri", "hey alexa", "hey jarvis", "okay google",
    "hey", "mono", "monopoly", "monotone", "monologue", "hey there",
    "hello mono", "hey buddy", "hey honey", "hey morning", "good morning",
    "hey mono phone", "hey motor", "hey moment", "hey money", "hey monkey",
    "hey monday", "hey monster", "hey mountain", "a mono", "the mono",
    "hey no", "hey moe", "hey mo", "hey mon", "hey mono chrome",
    "what time is it", "turn on the lights", "play some music",
    "how is the weather today", "set a timer for five minutes",
    "call mom please", "send a message", "open the door",
    "thank you very much", "see you tomorrow", "i love this song",
    "the cat is sleeping", "we are going home now", "dinner is ready",
    "happy birthday to you", "let us go to school", "read me the news",
    "turn off the tv", "volume up please", "stop the alarm",
    "hey mono is a robot", "mono is cute", "hey robot", "hey computer",
]
WORDS = ("time day people way man world life hand part child eye woman place work week case point "
         "government company system program question night home water room mother area money story "
         "fact month lot right study book word business issue side kind head house service friend "
         "father power hour game line end member law car city community name team minute idea body "
         "information back parent face others level office door health person art war history party "
         "result change morning reason research girl boy moment air teacher force education love").split()

def random_sentence():
    n = rng.randrange(3, 9)
    return " ".join(rng.choice(WORDS) for _ in range(n))

def make_clip(text, holdout=False):
    """구절 앞뒤 침묵/노이즈 패딩한 클립과 구절 구간(초) 반환"""
    phrase = synth_clip(text, holdout)
    phrase = augment(phrase)
    pre = rng.uniform(0.4, 1.1); post = rng.uniform(0.15, 0.55)
    clip = np.concatenate([np.zeros(int(pre*16000), np.float32), phrase,
                           np.zeros(int(post*16000), np.float32)])
    if rng.random() < 0.6:  # 배경 노이즈 전체
        nz = noise(len(clip), rng.randrange(3)) * rng.uniform(0.003, 0.03)
        clip = np.clip(clip + nz, -1, 1)
    return clip.astype(np.float32), pre, pre + len(phrase)/16000

def extract(text, label, holdout=False):
    clip, p_start, p_end = make_clip(text, holdout)
    emb = embeddings_batch(clip)
    wins = windows_from_emb(emb)
    if len(wins) == 0:
        return [], []
    # 윈도우 i의 끝 시각: 임베딩 i+15, 임베딩 k는 mel (76+8k)프레임=10ms단위 -> (76+8k)*0.01초 부근
    ends = np.array([(76 + 8*(i+15)) * 0.01 for i in range(len(wins))])
    X, y = [], []
    if label == 1:
        for i, e in enumerate(ends):
            if p_end - 0.05 <= e <= p_end + 0.45:
                X.append(wins[i]); y.append(1)
            elif e < p_start + 0.25:
                if rng.random() < 0.35:
                    X.append(wins[i]); y.append(0)
    else:
        idx = list(range(len(wins)))
        rng.shuffle(idx)
        for i in idx[:6]:
            X.append(wins[i]); y.append(0)
    return X, y

def _worker_init():
    tts.load_voices()

def _task(args):
    kind, holdout, seed = args
    global rng, np_rng
    rng = random.Random(seed); np_rng = np.random.default_rng(seed)
    if kind == "pos":
        text = rng.choice(POS_TEXTS); label = 1
    elif kind == "noise":
        clip = noise(32000, rng.randrange(3)) * rng.uniform(0.01, 0.4)
        if rng.random() < 0.3:
            clip = np.zeros(32000, np.float32)
        wins = windows_from_emb(embeddings_batch(clip.astype(np.float32)))
        if len(wins) == 0:
            return holdout, [], []
        idx = [rng.randrange(len(wins)) for _ in range(min(4, len(wins)))]
        return holdout, [wins[i] for i in idx], [0]*len(idx)
    else:
        text = rng.choice(NEG_TEXTS) if rng.random() < 0.75 else random_sentence(); label = 0
    try:
        X, y = extract(text, label, holdout)
    except Exception as e:
        return holdout, [], []
    return holdout, X, y

def main():
    from multiprocessing import Pool
    t0 = time.time()
    tasks = []
    seed = 1000
    for kind, count, holdout in [("pos",1100,False),("neg",1800,False),("noise",250,False),
                                 ("pos",200,True),("neg",350,True),("noise",50,True)]:
        for _ in range(count):
            tasks.append((kind, holdout, seed)); seed += 1
    rng.shuffle(tasks)
    sets = {False: ([], []), True: ([], [])}
    done = 0
    with Pool(3, initializer=_worker_init) as pool:
        for holdout, X, y in pool.imap_unordered(_task, tasks, chunksize=8):
            sets[holdout][0].extend(X); sets[holdout][1].extend(y)
            done += 1
            if done % 300 == 0:
                print(done, "/", len(tasks), f"{time.time()-t0:.0f}s", flush=True)
    for holdout, name in [(False, "train"), (True, "val")]:
        X, y = sets[holdout]
        X = np.stack(X).astype(np.float32); y = np.array(y, np.float32)
        np.savez_compressed(f"data/{name}.npz", X=X, y=y)
        print(name, X.shape, "pos", int(y.sum()), "neg", int(len(y)-y.sum()))
    print("done", round(time.time()-t0), "s")

if __name__ == "__main__":
    main()
