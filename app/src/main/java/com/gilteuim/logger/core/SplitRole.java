package com.gilteuim.logger.core;

/** 세션 split_role(train/val/test_internal/test_external) 과 건물별 기본값. */
public final class SplitRole {
    private SplitRole() {}

    public static final String[] ALL = {"train", "val", "test_internal", "test_external", "dev"};
    public static final String TRAIN = "train", VAL = "val", TEST_INTERNAL = "test_internal", TEST_EXTERNAL = "test_external", DEV = "dev";

    /** 2026-12-13 경로: 부평·동암=train, 백운=val, 간석=test_external(고정), dev_home=dev, 그 외=train. */
    public static String defaultFor(String buildingCode) {
        if ("ganseok_stn".equals(buildingCode)) return TEST_EXTERNAL;
        if ("baegun_stn".equals(buildingCode)) return VAL;
        if ("dev_home".equals(buildingCode)) return DEV; // 개발자 테스트(집): 연구 데이터 아님
        return TRAIN;
    }

    public static boolean isValid(String s) {
        for (String a : ALL) if (a.equals(s)) return true;
        return false;
    }

    /** 프리셋 외 건물의 building_id: 행 id 기반. */
    public static String customCode(long rowId) { return "custom_" + rowId; }
}
