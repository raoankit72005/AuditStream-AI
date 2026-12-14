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

    record Shap(float velocity, float amountRatio, float coldStart, float baseLogOdds) {}
    record Prediction(float probability, Shap shap, float anomaly, float threshold) {}

    RiskModel() throws IOException, OrtException, XGBoostError {
        trees = XGBoost.loadModel(new ClassPathResource("fraud.json").getContentAsByteArray());
        trees.setParam("nthread", 1);
        threshold = Float.parseFloat(new String(new ClassPathResource("vae-threshold.txt").getContentAsByteArray()));
        var file = new ClassPathResource("risk.onnx.b64");
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            vae = env.createSession(Base64.getMimeDecoder().decode(file.getContentAsByteArray()), options);
        }
    }

    Prediction predict(int velocity, double ratio, long previous) throws OrtException, XGBoostError {
        float[] row = {Math.min(velocity, 10) / 10f, (float) Math.min(ratio, 10) / 10f, previous == 0 ? 1f : 0f};
        var data = new DMatrix(row, 1, 3, Float.NaN);
        try (var input = OnnxTensor.createTensor(env, new float[][] {row});
             var result = vae.run(Map.of("features", input))) {
            float[] values = trees.predictContrib(data, 0)[0];
            var shap = new Shap(values[0], values[1], values[2], values[3]);
            return new Prediction(trees.predict(data)[0][0], shap, ((float[]) result.get(0).getValue())[0], threshold);
        } finally {
            data.dispose();
        }
    }

    public void close() throws OrtException {
        trees.dispose();
        vae.close();
    }
}
