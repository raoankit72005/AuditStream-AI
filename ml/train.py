"""Train on real procurement and payment records prepared by prepare.py."""
from base64 import b64encode
from pathlib import Path
import json
import numpy as np
import torch
from torch import nn
import onnxruntime as ort
import xgboost as xgb
from sklearn.metrics import average_precision_score, roc_auc_score

torch.manual_seed(42)
torch.set_num_threads(1)
root = Path(__file__).resolve().parents[1]
out = root / 'src/main/resources'
data = root / 'realdata'
report = json.loads((data/'sources.json').read_text())
# Fixed numerical check for JVM parity: 4 prior payments, 2x mean, 7 days since last,
# 60 days since first, and a whole-unit payment.
example = np.array([[np.log1p(4)/10,np.log(2)/8,np.log1p(7)/9,np.log1p(60)/9,1]], dtype='float32')


def train_trees():
    rows = np.load(data/'mexico.npz')
    x, y, year, group = (rows[k] for k in ['x','y','year','group'])
    train, val, test = year < 2020, year == 2020, year >= 2021
    assert train.sum()+val.sum()+test.sum() == len(x)
    booster = xgb.train(dict(objective='binary:logistic', tree_method='hist', max_depth=4,
                             min_child_weight=50, eta=.10, nthread=3, seed=42),
                        xgb.DMatrix(x[train], label=y[train]), num_boost_round=64)
    booster.save_model(out/'fraud.json')
    # Validation review budget: upper 5% of sanction-proxy scores, ties included.
    threshold = float(np.quantile(booster.inplace_predict(x[val]), .95))
    sample = xgb.DMatrix(x[test][:2048])
    np.testing.assert_allclose(booster.predict(sample, pred_contribs=True).sum(1),
                               booster.predict(sample, output_margin=True), atol=1e-5)
    def metrics(mask):
        pred = booster.inplace_predict(x[mask])
        truth = y[mask]
        flags = pred >= threshold
        return dict(rows=len(pred), positive=int(truth.sum()), prevalence=float(truth.mean()),
                    average_precision=float(average_precision_score(truth,pred)),
                    roc_auc=float(roc_auc_score(truth,pred)), alerts=int(flags.sum()),
                    precision=float(truth[flags].mean()) if flags.any() else None,
                    recall=float(flags[truth==1].mean()))
    unseen = test & ~np.isin(group,group[train|val])
    report['xgboost'] = dict(train=int(train.sum()),validation=int(val.sum()),threshold=threshold,
                              test=metrics(test),unseen_suppliers=metrics(unseen),
                              example=float(booster.inplace_predict(example)[0]))
    print(report['xgboost'],flush=True)


class VAE(nn.Module):
    def __init__(self):
        super().__init__()
        self.encoder = nn.Sequential(nn.Linear(5, 16), nn.Tanh(), nn.Linear(16, 4))
        self.decoder = nn.Sequential(nn.Linear(2, 16), nn.Tanh(), nn.Linear(16, 5))

    def forward(self, x):
        mu, logvar = self.encoder(x).chunk(2, dim=1)
        z = mu
        if self.training:
            z = mu + torch.randn_like(mu) * torch.exp(.5 * logvar)
        error = (x - self.decoder(z)).square().sum(1)
        kl = .5 * (mu.square() + logvar.exp() - logvar - 1).sum(1)
        return error + .01 * kl


def train_vae():
    rows = np.load(data/'cook.npz')
    year, x = rows['year'], rows['x']
    # Unlabelled payments. No assumption that every example is legitimate.
    train = torch.from_numpy(x[year<2024])
    val = torch.from_numpy(x[year==2024])
    test = x[year>=2025]
    model = VAE()
    optimizer = torch.optim.Adam(model.parameters(), lr=.004)
    for epoch in range(20):
        for batch in train[torch.randperm(len(train))].split(1024):
            loss = model(batch).mean()
            optimizer.zero_grad()
            loss.backward()
            optimizer.step()
    model.eval()
    with torch.no_grad():
        threshold = float(torch.quantile(model(val), .99))
        scores = model(torch.from_numpy(test)).numpy()
        probe = float(model(torch.from_numpy(example))[0])
    path = data/'risk.onnx'
    torch.onnx.export(model, torch.from_numpy(test[:1]), str(path), input_names=['features'],
                      output_names=['anomaly'], opset_version=17,
                      dynamic_axes={'features': {0:'batch'},'anomaly': {0:'batch'}})
    actual = ort.InferenceSession(str(path)).run(None, {'features':test})[0]
    np.testing.assert_allclose(scores, actual, atol=1e-6)
    (out/'risk.onnx.b64').write_text(b64encode(path.read_bytes()).decode()+'\n')
    report['vae'] = dict(train=len(train),validation=len(val),threshold=threshold,test=len(test),
                         alerts=int((scores>threshold).sum()), alert_rate=float((scores>threshold).mean()),
                         example=probe)
    print(report['vae'],flush=True)


if __name__ == '__main__':
    train_trees()
    train_vae()
    (out/'vae-threshold.txt').write_text(str(report['vae']['threshold'])+'\n')
    (out/'xgb-threshold.txt').write_text(str(report['xgboost']['threshold'])+'\n')
    (root/'ml/metrics.json').write_text(json.dumps(report,indent=2,allow_nan=False)+'\n')
