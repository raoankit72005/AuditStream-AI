"""Build prior-day vendor features. Only aggregated metrics and models belong in Git."""
from pathlib import Path
from zipfile import ZipFile
from hashlib import sha256
import shutil
import json
import numpy as np
import pandas as pd
import pyarrow.feather as ft

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT / 'realdata'
report = {}


def fingerprint(path):
    h = sha256()
    with path.open('rb') as stream:
        for block in iter(lambda: stream.read(2**20), b''):
            h.update(block)
    report[path.name] = h.hexdigest()


def features(name, dates, vendors, amounts, labels=None):
    # Keep same-day records out of each other's histories, regardless of CSV ordering.
    vendor = pd.factorize(vendors)[0].astype('int32')
    assert vendor.min() >= 0
    day = dates.to_numpy(dtype='datetime64[D]').astype('int32')
    cents = np.rint(amounts.to_numpy(dtype=float) * 100).astype('int64')
    assert cents.min() > 0
    order = np.lexsort((day, vendor))
    v, d, a = vendor[order], day[order], cents[order]
    ix = np.arange(len(v))
    new_vendor = np.r_[True, v[1:] != v[:-1]]
    new_day = new_vendor | np.r_[True, d[1:] != d[:-1]]
    first = np.maximum.accumulate(np.where(new_vendor, ix, 0))
    start = np.maximum.accumulate(np.where(new_day, ix, 0))
    count = start - first
    prefix = np.r_[np.int64(0), a.cumsum()]
    total = prefix[start] - prefix[first]
    ratio = np.divide(a.astype(float)*count, total, out=np.ones(len(v)), where=count > 0)
    gap = np.where(count > 0, d - d[start-1], 0)
    tenure = d - d[first]
    # Java RiskModel uses the same transforms. No currency amounts or supplier IDs are inputs.
    x = np.column_stack([np.log1p(count)/10, np.clip(np.log(ratio), -8, 8)/8,
                         np.log1p(gap)/9, np.log1p(tenure)/9, a % 100 == 0]).astype('float32')
    assert np.isfinite(x).all()
    years = dates.dt.year.to_numpy()[order]
    out = dict(x=x, year=years, group=v)
    if labels is not None:
        out['y'] = labels.to_numpy(dtype='int8')[order]
    np.savez(DATA / (name + '.npz'), **out)
    report[name] = dict(rows=len(x), vendors=int(v.max())+1,
                        start=str(dates.min().date()), end=str(dates.max().date()))
    print(report[name], flush=True)


def cook():
    path = DATA / 'cook.csv'
    fingerprint(path)
    df = pd.read_csv(path, dtype=str)
    df.columns = [' '.join(c.split()) for c in df.columns]
    amount = pd.to_numeric(df['PAYMENT AMOUNT'])
    ok = amount.gt(0) & df['PAYEE NUMBER'].notna()
    report['cook_excluded'] = int((~ok).sum())
    features('cook', pd.to_datetime(df.loc[ok, 'PAYMENT DATE'], format='%m/%d/%Y'),
             df.loc[ok, 'PAYEE NUMBER'], amount[ok])


def mexico():
    names = ['contracts2ml.feather', 'mxc11to22_base.feather']
    with ZipFile(DATA / 'mex.zip') as archive:
        for name in names:
            path = DATA / name
            with archive.open('data/processed_data/'+name) as src, path.open('wb') as dst:
                shutil.copyfileobj(src, dst, 2**20)
            fingerprint(path)
    keys = ['contract_code', 'supplier_name_clean']
    contracts = ft.read_table(DATA/names[0], columns=keys+['contract_price_mx','sanctionedB_I_all']).to_pandas()
    base = ft.read_table(DATA/names[1], columns=keys+['contract_initial_date']).to_pandas()
    # Contract codes are not globally unique. Fail closed on an archive with different row alignment.
    assert base[keys].equals(contracts[keys])
    assert set(contracts.sanctionedB_I_all.unique()) == {0,1}
    features('mexico', base.contract_initial_date, contracts.supplier_name_clean,
             contracts.contract_price_mx, contracts.sanctionedB_I_all)


if __name__ == '__main__':
    cook()
    mexico()
    (DATA/'sources.json').write_text(json.dumps(report, indent=2))
