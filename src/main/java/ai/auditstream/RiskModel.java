package ai.auditstream;

import ai.onnxruntime.*;
import java.io.IOException;
import java.util.Base64;
import java.util.Map;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

@Component
class RiskModel implements AutoCloseable {
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession session;

    RiskModel() throws IOException, OrtException {
        var file = new ClassPathResource("risk.onnx.b64");
        try (var options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            session = env.createSession(Base64.getMimeDecoder().decode(file.getContentAsByteArray()), options);
        }
    }

    float predict(int velocity, double ratio, long previous) throws OrtException {
        float[] row = {Math.min(velocity, 10) / 10f, (float) Math.min(ratio, 10) / 10f, previous == 0 ? 1f : 0f};
        try (var input = OnnxTensor.createTensor(env, new float[][] {row});
             var result = session.run(Map.of("features", input))) {
            return ((float[][]) result.get(0).getValue())[0][0];
        }
    }

    public void close() throws OrtException {
        session.close();
    }
}
