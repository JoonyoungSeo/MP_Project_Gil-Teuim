package com.gilteuim.logger.detect;

import android.content.Context;

import com.gilteuim.logger.detect.engine.ModelSpec;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** {@code assets/model_export.json} 을 로드·캐싱한다. 모델 파일 교체만으로 즉시 반영된다. */
public final class ModelLoader {
    public static final String ASSET_NAME = "model_export.json";
    private static volatile ModelSpec cached;

    private ModelLoader() {}

    public static synchronized ModelSpec load(Context ctx) throws Exception {
        if (cached != null) return cached;
        try (InputStream is = ctx.getApplicationContext().getAssets().open(ASSET_NAME)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            String json = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            cached = ModelSpec.fromJson(json);
            return cached;
        }
    }
}
