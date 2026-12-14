# AuditStream model card · mx-cook-v1

These models prioritize human review. Neither dataset contains verified fraud outcomes for the invoices this app receives. Do not automatically reject payments, label a supplier fraudulent or make a credit decision using these scores.

## Data provenance

- **Mexico.** Medina-Hernández, Kertész and Fazekas, [Scientific Reports (2026)](https://doi.org/10.1038/s41598-026-48873-w). The authors' [data link](https://github.com/mmedina-hdez/detecting_corruption_mexico/blob/7a51281d8fcc1f1e34685547685925bc254560fc/data.txt) provides a ZIP. We read contracts2ml.feather and mxc11to22_base.feather. Row correspondence is checked using both contract code and supplier identifier. We use contract start dates, MXN amounts and cleaned supplier names for grouping. The target is the authors' retrospective supplier-sanction indicator sanctionedB_I_all. Zero means no positive label here. It does not certify a clean contract. We did not replicate the paper's network model.
- **US.** [Cook County Check Register](https://datacatalog.cookcountyil.gov/Finance-Operations/Cook-County-Check-Register/4h27-5s9x). The snapshot spans 2016-12-05 to 2026-10-29. We grouped checks by county payee number and used payment date and USD amount. One check can pay for multiple invoices. Of 445,937 rows, 304 were excluded for nonpositive amounts or missing payee IDs. No fraud labels were available.
- Raw data, supplier identifiers and feature matrices are excluded from the repository and Docker context. [Metrics and SHA-256 fingerprints](metrics.json) identify the run. The live county export may change. Review the original providers' terms before reuse or redistribution. No license for the raw archives is granted here.

## Validation

| Model | Training | Validation | Held-out evaluation |
| --- | --- | --- | --- |
| XGBoost | 2011–19 · 1,741,595 | 2020 · 163,656 | 2021–22 · 403,657 |
| VAE | 2016–23 · 290,149 | 2024 · 47,255 | 2025–26 · 108,229 |

The time split tests later records. Sanctions may have occurred after the contract date. The target is retrospective and cannot measure prospective fraud prediction. No supplier name, ID, sanction field or future aggregate enters the features. Earlier observations within a test period can contribute to later feature histories, as they do in the app.

### Supplier screening

XGBoost uses 64 depth-4 trees. The alert cutoff is the validation score's 95th percentile, 0.127444, including ties. It is a review-budget heuristic. Of 403,657 held-out contracts, 12,922 carried the positive proxy and 26,519 were flagged.

| Test population | Rows | Positive rate | ROC AUC | Average precision | Alert precision | Recall |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| All later contracts | 403,657 | 3.20% | 0.705 | 0.123 | 12.61% | 25.88% |
| Suppliers absent through 2020 | 58,171 | 0.24% | 0.677 | 0.007 | 2.13% | 7.30% |

At the selected threshold, most alerts lack a positive proxy label and most positive records are missed. Performance is especially limited for unseen suppliers. The score is not calibrated for other countries or for invoice-level decisions.

### Payment anomalies

A 5–16–2 VAE uses a diagonal Gaussian encoder, stochastic training, and posterior-mean decoding during evaluation. The score is summed squared reconstruction error plus 0.01 times KL divergence to a standard normal. Training uses unlabeled payments, which may contain unusual events. The 99th percentile of 2024 validation scores (0.173071) sets the threshold. The VAE flagged 1,237 of 108,229 later payments (1.14%). This is an alert rate. Fraud precision, recall and false-positive rates cannot be inferred from this dataset.

## Inputs and serving

Only days strictly before each record contribute to its history. For a new vendor use count, gap and span of zero and a neutral amount ratio of one. Values are in the following order.

| Input | Transformation |
| --- | --- |
| Earlier record count | log1p(count) / 10 |
| Current amount divided by prior mean | ln(ratio) clipped to [-8,8], divided by 8 |
| Days since previous record | log1p(gap) / 9 |
| Days since first record | log1p(span) / 9 |
| Whole currency units | 1 if amount has no fractional part, otherwise 0 |

The production code groups by normalized vendor and currency and keeps invoices separate from direct events. It uses invoice issue dates or UTC event creation dates and excludes later uploads. The app does not preload source supplier histories. New deployments begin with sparse histories. Source jurisdictions, vendor identity quality, rounding conventions, reporting frequency and document types differ. Validate locally and recalibrate before any operational use.

API results include modelVersion, modelInputs, modelScore, supplierThreshold, shapLogOdds, vaeScore and vaeThreshold. Summing all SHAP terms including baseLogOdds and applying sigmoid reproduces modelScore. These contributions are associations, not causes. Existing saved results keep their original model outputs. Only new events use the new models.

## Reproduction

Use Python 3.12 and a virtual environment. From the repository root, create a realdata directory and download the authors' data.zip as realdata/mex.zip and the [county CSV](https://datacatalog.cookcountyil.gov/api/views/4h27-5s9x/rows.csv) as realdata/cook.csv. Allow at least 10 GB of free storage for the source and intermediate files in addition to the Python environment.

```sh
python -m pip install -r ml/requirements.txt
python ml/prepare.py
python ml/train.py
mvn test
docker compose up -d --build
```

Training used CPU builds of PyTorch 2.7.1 and XGBoost 3.0.4. The script checks TreeSHAP additivity and compares ONNX with PyTorch across the VAE test set. Java checks the bundled models against a fixed feature example from Python. Rebuild and deploy both models, both thresholds and metrics together.
