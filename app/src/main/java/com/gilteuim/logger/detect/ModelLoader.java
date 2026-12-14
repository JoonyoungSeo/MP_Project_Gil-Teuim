package com.gilteuim.logger.detect;

import android.content.Context;
import android.content.res.AssetManager;

import com.gilteuim.logger.BuildConfig;

import com.gilteuim.logger.detect.engine.ModelSpec;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** {@code assets/model_export.json} 을 로드·캐싱한다. 감지 앱은 전용 디코더 설정과 함께 검증한다. */
public final class ModelLoader {
    public static final String ASSET_NAME = "model_export.json";
    private static volatile ModelSpec cached;

    private ModelLoader() {}

    public static synchronized ModelSpec load(Context ctx) throws Exception {
        if (cached != null) return cached;
        AssetManager assets = ctx.getApplicationContext().getAssets();
        String model = read(assets, ASSET_NAME);
        if ("com.gilteuim.logger.detect".equals(BuildConfig.APPLICATION_ID)) {
            ModelSpec parsed = ModelSpec.fromJson(model, read(assets, "decoder_config.json"));
            if (parsed.decoding.pressureDeltaIndex < 0) {
                throw new java.io.IOException("Detection build requires the pressure decoder");
            }
            cached = parsed;
        } else {
            cached = ModelSpec.fromJson(model);
        }
        return cached;
    }

    private static String read(AssetManager assets, String name) throws java.io.IOException {
        try (InputStream is = assets.open(name)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            return bos.toString(StandardCharsets.UTF_8.name());
        }
    }
}
