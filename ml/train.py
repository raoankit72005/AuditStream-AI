"""Generate a reproducible demonstration classifier. No real payment data is used."""
from pathlib import Path
from base64 import b64encode
import numpy as np
import onnx
from onnx import helper as h, TensorProto as T
import onnxruntime as ort

rng = np.random.default_rng(42)
n = 12000
# Inputs are clipped velocity, amount relative to previous mean, and cold start.
x = np.column_stack([np.minimum(rng.poisson(2, n), 10) / 10,
                     np.minimum(rng.lognormal(0, 1, n), 10) / 10,
                     rng.binomial(1, 0.2, n)]).astype(np.float32)
x[x[:, 2] == 1, 1] = 0.1

def sigmoid(z):
    return 1 / (1 + np.exp(-z))

y = (rng.random((n, 1)) < sigmoid(x @ [[8], [7], [1]] - 5)).astype(np.float32)
w = np.zeros((3, 1), dtype=np.float32)
b = np.zeros(1, dtype=np.float32)
for _ in range(1600):
    error = sigmoid(x[:10000] @ w + b) - y[:10000]
    w -= 2 * (x[:10000].T @ error) / 10000
    b -= 2 * error.mean()

graph = h.make_graph([
    h.make_node("Gemm", ["features", "weights", "bias"], ["logit"]),
    h.make_node("Sigmoid", ["logit"], ["risk"])], "synthetic-risk",
    [h.make_tensor_value_info("features", T.FLOAT, [None, 3])],
    [h.make_tensor_value_info("risk", T.FLOAT, [None, 1])],
    [onnx.numpy_helper.from_array(w, "weights"), onnx.numpy_helper.from_array(b, "bias")])
model = h.make_model(graph, opset_imports=[h.make_opsetid("", 17)], ir_version=9)
onnx.checker.check_model(model)
raw = model.SerializeToString()
scores = ort.InferenceSession(raw).run(None, {"features": x[10000:]})[0]
np.testing.assert_allclose(scores, sigmoid(x[10000:] @ w + b), atol=1e-6)
print("Synthetic held-out Brier score", float(np.mean((scores - y[10000:]) ** 2)))
out = Path(__file__).resolve().parents[1] / "src/main/resources/risk.onnx.b64"
out.write_text(b64encode(raw).decode() + "\n")
