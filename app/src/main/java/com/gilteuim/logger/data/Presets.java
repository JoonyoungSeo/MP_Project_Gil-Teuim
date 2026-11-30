package com.gilteuim.logger.data;

/** 기본 건물 프리셋. 층·로비는 비워 두고 사용자가 현장에서 추가/수정한다. */
public final class Presets {
    private Presets() {}

    public static final String[][] BUILDINGS = {
            {"inha_60th", "인하대학교 60주년기념관"},   // A1: 엘리베이터·계단·대기/통과·입구 재식별
            {"inha_univ_stn", "인하대역"},             // A2: 수인분당선 지하역, 에스컬레이터(+엘리베이터)
            {"ganseok_stn", "간석역"},                 // B: 미학습 외부 시험 전용
            {"dev_home", "개발 테스트(집) — 연구 데이터 아님"}, // split_role=dev
    };

    /** 코드가 없는 프리셋만 삽입(멱등). */
    public static void seed(AppDao dao) {
        for (String[] p : BUILDINGS) {
            if (dao.buildingByCode(p[0]) == null) {
                BuildingEntity b = new BuildingEntity();
                b.code = p[0];
                b.name = p[1];
                dao.insertBuilding(b);
            }
        }
    }
}
