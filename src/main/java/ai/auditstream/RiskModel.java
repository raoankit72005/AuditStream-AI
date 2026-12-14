package ai.auditstream;

import ai.onnxruntime.*;
import java.io.IOException;
import java.util.Base64;
import java.util.Map;
import ml.dmlc.xgboost4j.java.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
class RiskModel implements AutoCloseable {
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession vae;
    private final Booster trees;
    private final float threshold;

    private final float supplierThreshold;

    record History(long earlierCount, double relativeAmount, int gapDays, int spanDays, boolean wholeUnits) {
        float[] features() {
            return new float[]{
                (float)(Math.log1p(earlierCount)/10),
                (float)(Math.clamp(Math.log(relativeAmount), -8.0, 8.0)/8),
                (float)(Math.log1p(gapDays)/9),
                (float)(Math.log1p(spanDays)/9),
                wholeUnits ? 1f : 0f
            };
        }
    }
    record Shap(float earlierCount, float relativeAmount, float gapDays, float spanDays,
                float wholeUnits, float baseLogOdds) {}
    record Prediction(float supplierScore, float supplierThreshold, Shap shap, float anomaly, float threshold) {}

    RiskModel() throws IOException, OrtException, XGBoostError {
        trees = XGBoost.loadModel(new ClassPathResource("fraud.json").getContentAsByteArray());
        trees.setParam("nthread", 1);
        threshold = Float.parseFloat(new String(new ClassPathResource("vae-threshold.txt").getContentAsByteArray()));
        supplierThreshold = Float.parseFloat(new String(new ClassPathResource("xgb-threshold.txt").getContentAsByteArray()));
        var file = new ClassPathResource("risk.onnx.b64");
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            vae = env.createSession(Base64.getMimeDecoder().decode(file.getContentAsByteArray()), options);
        }
    }

    Prediction predict(History history) throws OrtException, XGBoostError {
        float[] row = history.features();
        var data = new DMatrix(row, 1, row.length, Float.NaN);
        try (var input = OnnxTensor.createTensor(env, new float[][] {row});
             var result = vae.run(Map.of("features", input))) {
            float[] values = trees.predictContrib(data, 0)[0];
            var shap = new Shap(values[0], values[1], values[2], values[3], values[4], values[5]);
            return new Prediction(trees.predict(data)[0][0], supplierThreshold, shap, ((float[]) result.get(0).getValue())[0], threshold);
        } finally {
            data.dispose();
        }
    }

    public void close() throws OrtException {
        trees.dispose();
        vae.close();
    }
}
