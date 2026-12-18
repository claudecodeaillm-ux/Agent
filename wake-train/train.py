"""hey mono 분류기 학습 (numpy MLP) + ONNX 내보내기.
입력 (16,96) flatten -> LayerNorm -> 128 ReLU -> Dropout -> 64 ReLU -> 1 Sigmoid
openWakeWord 사전학습 분류기와 같은 입출력 규격: x.1 [1,16,96] -> [1,1]
"""
import numpy as np

rng = np.random.default_rng(7)

def load(name):
    d = np.load(f"data/{name}.npz")
    return d["X"].reshape(len(d["X"]), -1), d["y"]

class MLP:
    def __init__(self, din=1536, h1=128, h2=64):
        def init(a, b): return (rng.standard_normal((a, b)) * np.sqrt(2.0 / a)).astype(np.float32)
        self.W1, self.b1 = init(din, h1), np.zeros(h1, np.float32)
        self.W2, self.b2 = init(h1, h2), np.zeros(h2, np.float32)
        self.W3, self.b3 = init(h2, 1), np.zeros(1, np.float32)
        self.ln_g, self.ln_b = np.ones(din, np.float32), np.zeros(din, np.float32)
        self.params = [self.W1, self.b1, self.W2, self.b2, self.W3, self.b3, self.ln_g, self.ln_b]
        self.m = [np.zeros_like(p) for p in self.params]
        self.v = [np.zeros_like(p) for p in self.params]
        self.t = 0

    def forward(self, x, train=False):
        mu = x.mean(1, keepdims=True); var = x.var(1, keepdims=True)
        xhat = (x - mu) / np.sqrt(var + 1e-5)
        xn = xhat * self.ln_g + self.ln_b
        z1 = xn @ self.W1 + self.b1; a1 = np.maximum(z1, 0)
        mask = None
        if train:
            mask = (rng.random(a1.shape) > 0.25).astype(np.float32) / 0.75
            a1d = a1 * mask
        else:
            a1d = a1
        z2 = a1d @ self.W2 + self.b2; a2 = np.maximum(z2, 0)
        logit = (a2 @ self.W3 + self.b3).reshape(-1)
        cache = (x, mu, var, xhat, xn, z1, a1, mask, a1d, z2, a2)
        return logit, cache

    def predict(self, x):
        logit, _ = self.forward(x)
        return 1 / (1 + np.exp(-logit))

    def step(self, x, y, w, lr=1e-3, wd=1e-4):
        n = len(x)
        logit, (x0, mu, var, xhat, xn, z1, a1, mask, a1d, z2, a2) = self.forward(x, train=True)
        p = 1 / (1 + np.exp(-logit))
        dlogit = ((p - y) * w / w.sum()).reshape(-1, 1)
        dW3 = a2.T @ dlogit + wd * self.W3; db3 = dlogit.sum(0)
        da2 = dlogit @ self.W3.T; dz2 = da2 * (z2 > 0)
        dW2 = a1d.T @ dz2 + wd * self.W2; db2 = dz2.sum(0)
        da1d = dz2 @ self.W2.T; da1 = da1d * mask; dz1 = da1 * (z1 > 0)
        dW1 = xn.T @ dz1 + wd * self.W1; db1 = dz1.sum(0)
        dxn = dz1 @ self.W1.T
        dln_g = (dxn * xhat).sum(0); dln_b = dxn.sum(0)
        grads = [dW1, db1, dW2, db2, dW3, db3, dln_g, dln_b]
        self.t += 1
        for i, (param, g) in enumerate(zip(self.params, grads)):
            self.m[i] = 0.9 * self.m[i] + 0.1 * g
            self.v[i] = 0.999 * self.v[i] + 0.001 * g * g
            mh = self.m[i] / (1 - 0.9 ** self.t)
            vh = self.v[i] / (1 - 0.999 ** self.t)
            param -= lr * mh / (np.sqrt(vh) + 1e-8)
        loss = -np.mean(w * (y * np.log(p + 1e-9) + (1 - y) * np.log(1 - p + 1e-9)))
        return loss

def evaluate(model, X, y, label):
    p = model.predict(X)
    for th in (0.3, 0.5, 0.7):
        tp = ((p >= th) & (y == 1)).sum(); fn = ((p < th) & (y == 1)).sum()
        fp = ((p >= th) & (y == 0)).sum(); tn = ((p < th) & (y == 0)).sum()
        print(f"{label} th={th}: recall {tp/(tp+fn+1e-9):.3f} fpr {fp/(fp+tn+1e-9):.4f} "
              f"tp{tp} fn{fn} fp{fp} tn{tn}")
    return p

def main():
    Xtr, ytr = load("train"); Xva, yva = load("val")
    import os
    if os.path.exists("data/hard_neg.npz"):
        Xh, yh = load("hard_neg")
        Xtr = np.concatenate([Xtr, Xh, Xh]); ytr = np.concatenate([ytr, yh, yh])
        print("hard negatives added x2:", len(Xh))
    print("train", Xtr.shape, "pos", int(ytr.sum()), "| val", Xva.shape, "pos", int(yva.sum()))
    model = MLP()
    # 클래스 가중치: 부정 오탐 억제 위해 부정 가중
    w_all = np.where(ytr == 1, 1.0, 2.0).astype(np.float32)
    best = (0, None)
    epochs, bs = 60, 256
    for epoch in range(epochs):
        lr = 1e-3 * (0.5 ** (epoch // 20))
        idx = rng.permutation(len(Xtr))
        losses = []
        for i in range(0, len(idx), bs):
            b = idx[i:i+bs]
            losses.append(model.step(Xtr[b], ytr[b], w_all[b], lr=lr))
        if epoch % 5 == 4 or epoch == epochs - 1:
            p = model.predict(Xva)
            rec = ((p >= 0.5) & (yva == 1)).sum() / max((yva == 1).sum(), 1)
            fpr = ((p >= 0.5) & (yva == 0)).sum() / max((yva == 0).sum(), 1)
            score = rec - 2 * fpr
            print(f"epoch {epoch+1} loss {np.mean(losses):.4f} val recall {rec:.3f} fpr {fpr:.4f}")
            if score > best[0]:
                best = (score, [p_.copy() for p_ in model.params])
    if best[1] is not None:
        for param, saved in zip(model.params, best[1]):
            param[:] = saved
    print("== final ==")
    evaluate(model, Xtr, ytr, "train")
    evaluate(model, Xva, yva, "val")
    np.savez("data/weights.npz", W1=model.W1, b1=model.b1, W2=model.W2, b2=model.b2,
             W3=model.W3, b3=model.b3, ln_g=model.ln_g, ln_b=model.ln_b)
    export_onnx(model, "hey_mono.onnx")

def export_onnx(model, path):
    import onnx
    from onnx import helper, TensorProto, numpy_helper
    inits = []
    def init(name, arr):
        inits.append(numpy_helper.from_array(arr.astype(np.float32), name=name))
        return name
    nodes = [
        helper.make_node("Flatten", ["x.1"], ["flat"], axis=1),
        helper.make_node("LayerNormalization", ["flat", init("ln_g", model.ln_g), init("ln_b", model.ln_b)],
                         ["norm"], axis=-1, epsilon=1e-5),
        helper.make_node("Gemm", ["norm", init("W1", model.W1), init("b1", model.b1)], ["z1"]),
        helper.make_node("Relu", ["z1"], ["a1"]),
        helper.make_node("Gemm", ["a1", init("W2", model.W2), init("b2", model.b2)], ["z2"]),
        helper.make_node("Relu", ["z2"], ["a2"]),
        helper.make_node("Gemm", ["a2", init("W3", model.W3), init("b3", model.b3)], ["logit"]),
        helper.make_node("Sigmoid", ["logit"], ["score"]),
    ]
    graph = helper.make_graph(
        nodes, "hey_mono",
        [helper.make_tensor_value_info("x.1", TensorProto.FLOAT, [1, 16, 96])],
        [helper.make_tensor_value_info("score", TensorProto.FLOAT, [1, 1])],
        inits)
    m = helper.make_model(graph, producer_name="mono-depiy",
                          opset_imports=[helper.make_opsetid("", 17)])
    m.ir_version = 8
    onnx.checker.check_model(m)
    onnx.save(m, path)
    print("saved", path)

if __name__ == "__main__":
    main()
