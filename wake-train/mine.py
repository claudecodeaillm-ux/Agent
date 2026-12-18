"""하드 네거티브 마이닝: 헷갈리는 구절에서 현재 모델이 높게 점수 매기는 윈도우 수집."""
import numpy as np, random, time
import gen_data, tts
from gen_data import embeddings_batch, windows_from_emb, make_clip

HARD = ["hey momo", "hey mona", "hey mom", "mono", "hey mo", "hey mon",
        "hey morrow", "hey motor", "hey moment", "hey money", "hey monday",
        "hey monkey", "hey monster", "monopoly", "monotone", "hey man",
        "hey honey", "hey morning", "a mono", "the mono", "hello mono",
        "hey no", "hey moe", "hey mow no", "mono is cute"]

_w = None
def score_windows(wins):
    global _w
    if _w is None:
        _w = np.load("data/weights.npz")
    x = wins.reshape(len(wins), -1)
    mu = x.mean(1, keepdims=True); var = x.var(1, keepdims=True)
    xn = (x - mu) / np.sqrt(var + 1e-5) * _w["ln_g"] + _w["ln_b"]
    a1 = np.maximum(xn @ _w["W1"] + _w["b1"], 0)
    a2 = np.maximum(a1 @ _w["W2"] + _w["b2"], 0)
    logit = (a2 @ _w["W3"] + _w["b3"]).reshape(-1)
    return 1 / (1 + np.exp(-logit))

def _init():
    tts.load_voices()

def _task(seed):
    gen_data.rng = random.Random(seed)
    gen_data.np_rng = np.random.default_rng(seed)
    text = gen_data.rng.choice(HARD)
    try:
        clip, ps, pe = make_clip(text, False)
    except Exception:
        return []
    clip = np.concatenate([np.zeros(16000, np.float32), clip, np.zeros(16000, np.float32)])
    wins = windows_from_emb(embeddings_batch(clip))
    if len(wins) == 0:
        return []
    scores = score_windows(wins)
    idx = np.argsort(scores)[::-1][:4]
    return [wins[i] for i in idx if scores[i] > 0.05]

def main():
    from multiprocessing import Pool
    t0 = time.time()
    tasks = list(range(5000, 5000 + 900))
    out = []
    with Pool(3, initializer=_init) as pool:
        for i, wins in enumerate(pool.imap_unordered(_task, tasks, chunksize=4)):
            out.extend(wins)
            if (i + 1) % 200 == 0:
                print(i + 1, "clips, hard windows", len(out), f"{time.time()-t0:.0f}s", flush=True)
    X = np.stack(out).astype(np.float32)
    np.savez_compressed("data/hard_neg.npz", X=X, y=np.zeros(len(X), np.float32))
    print("hard_neg", X.shape, round(time.time() - t0), "s")

if __name__ == "__main__":
    main()
