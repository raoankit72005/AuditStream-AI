"""Rebuild the demonstration models. All observations and labels are synthetic."""
from base64 import b64encode
from pathlib import Path
import numpy as np
import torch
from torch import nn
import onnxruntime as ort
import xgboost as xgb

torch.manual_seed(42)
torch.set_num_threads(1)
rng = np.random.default_rng(42)
out = Path(__file__).resolve().parents[1] / "src/main/resources"


def sample(n):
    unusual = rng.random(n) < 0.18
    count = 1 + rng.poisson(np.where(unusual, 4.5, 0.9))
    cold = (count == 1) & (rng.random(n) < 0.35)
    ratio = rng.lognormal(np.where(unusual, 1.4, 0), np.where(unusual, .9, .44))
    ratio[cold] = 1
    logit = -6 + .72 * count + 1.75 * np.log(ratio) + .7 * cold
    labels = rng.random(n) < 1 / (1 + np.exp(-logit))
    features = np.column_stack((np.minimum(count, 10)/10, np.minimum(ratio, 10)/10, cold))
    return features.astype("float32"), labels


train, y = sample(16000)
val, vy = sample(3000)
test, ty = sample(4000)
booster = xgb.train(dict(objective="binary:logistic", max_depth=3, eta=.15, nthread=1, seed=42),
                    xgb.DMatrix(train, label=y), num_boost_round=32)
booster.save_model(out / "fraud.json")
matrix = xgb.DMatrix(test)
scores = booster.predict(matrix)
contrib = booster.predict(matrix, pred_contribs=True)
np.testing.assert_allclose(contrib.sum(1), booster.predict(matrix, output_margin=True), atol=4e-6)


class VAE(nn.Module):
    def __init__(self):
        super().__init__()
        self.encoder = nn.Sequential(nn.Linear(3, 12), nn.Tanh(), nn.Linear(12, 2))
        self.decoder = nn.Sequential(nn.Linear(1, 12), nn.Tanh(), nn.Linear(12, 3))

    def forward(self, x):
        mu, logvar = self.encoder(x).chunk(2, dim=1)
        z = mu
        if self.training:
            z = mu + torch.randn_like(mu) * torch.exp(.5 * logvar)
        error = (x - self.decoder(z)).square().sum(1)
        kl = .5 * (mu.square() + logvar.exp() - logvar - 1).sum(1)
        return error + .01 * kl


model = VAE()
optimizer = torch.optim.Adam(model.parameters(), lr=.006)
normal = torch.from_numpy(train[~y])
for epoch in range(40):
    for batch in normal[torch.randperm(len(normal))].split(256):
        loss = model(batch).mean()
        optimizer.zero_grad()
        loss.backward()
        optimizer.step()

model.eval()
with torch.no_grad():
    threshold = float(torch.quantile(model(torch.from_numpy(val[~vy])), .99))
    anomaly = model(torch.from_numpy(test)).numpy()
path = out / "risk.onnx"
torch.onnx.export(model, torch.from_numpy(test[:1]), str(path), input_names=["features"],
                  output_names=["anomaly"], opset_version=17,
                  dynamic_axes={"features": {0: "batch"}, "anomaly": {0: "batch"}})
actual = ort.InferenceSession(str(path)).run(None, {"features": test})[0]
np.testing.assert_allclose(anomaly, actual, atol=1e-6)
(out / "risk.onnx.b64").write_text(b64encode(path.read_bytes()).decode() + "\n")
path.unlink()
(out / "vae-threshold.txt").write_text(f"{threshold}\n")
print("Synthetic holdout only. Rows:", len(ty), "positives:", int(ty.sum()))
print("XGBoost Brier", np.mean((scores-ty)**2), "VAE threshold", threshold)
for name, flagged in [("XGBoost", scores >= .7), ("VAE", anomaly > threshold)]:
    print(name, "precision", ty[flagged].mean(), "recall", flagged[ty].mean(),
          "false positive rate", flagged[~ty].mean())
