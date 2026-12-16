package com.example.jannatai;

import android.content.Context;
import android.system.Os;

import org.json.JSONObject;

import ai.onnxruntime.NodeInfo;
import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.TensorInfo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Array;
import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.Map;

public final class HeedOnnxModel implements AutoCloseable {
    private static final String MODEL_ASSET = "wakeword/wake.onnx";
    private static final String CONFIG_ASSET = "wakeword/wake.json";

    private static final String INPUT_NAME = "mel";
    private static final String OUTPUT_NAME = "logit";

    private static final long[] INPUT_SHAPE = {1, 40, 101};
    private static final int INPUT_SIZE = 40 * 101;

    private final OrtEnvironment environment;
    private final OrtSession session;
    private final float threshold;

    public HeedOnnxModel(Context context) throws Exception {
        Context app = context.getApplicationContext();

        JSONObject config;
        try (InputStream in = app.getAssets().open(CONFIG_ASSET)) {
            config = new JSONObject(
                new String(readAll(in), "UTF-8")
            );
        }

        float configuredThreshold =
            (float) config.optDouble("threshold", 0.621);

        if (Float.isNaN(configuredThreshold)
                || Float.isInfinite(configuredThreshold)
                || configuredThreshold < 0.0f
                || configuredThreshold > 1.0f) {
            throw new IllegalArgumentException(
                "Invalid wake-word threshold: " + configuredThreshold
            );
        }
        threshold = configuredThreshold;

        File modelFile = new File(
            app.getFilesDir(), "wakeword_model.onnx"
        );

        // Always refresh the private model from the current APK asset.
        // Rename atomically so a failed copy cannot corrupt the old file.
        File tempFile = File.createTempFile(
            "wakeword_model_", ".onnx.tmp", app.getFilesDir()
        );

        try {
            try (InputStream in = app.getAssets().open(MODEL_ASSET);
                 FileOutputStream out = new FileOutputStream(tempFile)) {
                byte[] buffer = new byte[8192];
                int count;

                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                }

                out.flush();
                out.getFD().sync();
            }

            if (tempFile.length() <= 0) {
                throw new IllegalStateException(
                    "Bundled ONNX model asset is empty"
                );
            }

            Os.rename(
                tempFile.getAbsolutePath(),
                modelFile.getAbsolutePath()
            );
        } finally {
            if (tempFile.exists()) {
                // Only the temporary copy is removed here.
                tempFile.delete();
            }
        }

        environment = OrtEnvironment.getEnvironment();

        OrtSession createdSession;
        OrtSession.SessionOptions options =
            new OrtSession.SessionOptions();

        try {
            createdSession = environment.createSession(
                modelFile.getAbsolutePath(), options
            );
        } finally {
            options.close();
        }

        try {
            validateSession(createdSession);
        } catch (Exception e) {
            createdSession.close();
            throw e;
        }

        session = createdSession;
    }

    private static void validateSession(OrtSession candidate)
            throws Exception {
        if (candidate.getNumInputs() != 1
                || candidate.getNumOutputs() != 1) {
            throw new IllegalStateException(
                "Expected exactly one ONNX input and output; found "
                + candidate.getNumInputs() + " inputs and "
                + candidate.getNumOutputs() + " outputs"
            );
        }

        Map<String, NodeInfo> inputs = candidate.getInputInfo();
        Map<String, NodeInfo> outputs = candidate.getOutputInfo();

        validateTensor(
            inputs, INPUT_NAME,
            new long[] {-1, 40, 101},
            new long[] {1, 40, 101},
            "input"
        );

        validateTensor(
            outputs, OUTPUT_NAME,
            new long[] {-1},
            new long[] {1},
            "output"
        );
    }

    private static void validateTensor(
            Map<String, NodeInfo> nodes,
            String expectedName,
            long[] dynamicShape,
            long[] fixedShape,
            String direction) {

        NodeInfo node = nodes.get(expectedName);

        if (node == null || !expectedName.equals(node.getName())) {
            throw new IllegalStateException(
                "ONNX " + direction + " name mismatch; expected "
                + expectedName + ", found " + nodes.keySet()
            );
        }

        if (!(node.getInfo() instanceof TensorInfo)) {
            throw new IllegalStateException(
                "ONNX " + direction + " is not a tensor"
            );
        }

        TensorInfo tensorInfo = (TensorInfo) node.getInfo();

        if (tensorInfo.type != OnnxJavaType.FLOAT) {
            throw new IllegalStateException(
                "ONNX " + direction + " must be FLOAT; found "
                + tensorInfo.type
            );
        }

        long[] actualShape = tensorInfo.getShape();

        if (!matchesShape(actualShape, dynamicShape)
                && !matchesShape(actualShape, fixedShape)) {
            throw new IllegalStateException(
                "ONNX " + direction + " shape mismatch; found "
                + java.util.Arrays.toString(actualShape)
            );
        }
    }

    private static boolean matchesShape(
            long[] actual, long[] expected) {
        if (actual == null || actual.length != expected.length) {
            return false;
        }

        for (int i = 0; i < actual.length; i++) {
            if (actual[i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    public synchronized float predict(float[] melFeatures)
            throws Exception {
        if (melFeatures == null || melFeatures.length != INPUT_SIZE) {
            throw new IllegalArgumentException(
                "Expected 4040 Mel values; received "
                + (melFeatures == null ? "null" : melFeatures.length)
            );
        }

        try (OnnxTensor tensor = OnnxTensor.createTensor(
                 environment,
                 FloatBuffer.wrap(melFeatures),
                 INPUT_SHAPE
             );
             OrtSession.Result result = session.run(
                 Collections.singletonMap(INPUT_NAME, tensor)
             )) {

            if (result.size() != 1) {
                throw new IllegalStateException(
                    "Expected one ONNX output; received " + result.size()
                );
            }

            Object output = result.get(0).getValue();
            double logit = firstNumber(output);

            // Numerically stable sigmoid.
            double probability;
            if (logit >= 0) {
                probability = 1.0 / (1.0 + Math.exp(-logit));
            } else {
                double e = Math.exp(logit);
                probability = e / (1.0 + e);
            }

            return (float) probability;
        }
    }

    public float getThreshold() {
        return threshold;
    }

    private static double firstNumber(Object value) {
        if (value instanceof Number) {
            return ((Number) value).doubleValue();
        }

        if (value != null && value.getClass().isArray()
                && Array.getLength(value) > 0) {
            return firstNumber(Array.get(value, 0));
        }

        throw new IllegalStateException(
            "Unexpected ONNX output type: "
            + (value == null ? "null" : value.getClass().getName())
        );
    }

    private static byte[] readAll(InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out =
            new java.io.ByteArrayOutputStream();

        byte[] buffer = new byte[4096];
        int count;

        while ((count = in.read(buffer)) != -1) {
            out.write(buffer, 0, count);
        }

        return out.toByteArray();
    }

    @Override
    public synchronized void close() throws Exception {
        session.close();
    }
}
