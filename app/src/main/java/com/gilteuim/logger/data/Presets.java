package com.gilteuim.logger.data;

/**
 * 기본 건물 프리셋(2026-12-13 경로: 경인선 4개 역). 층·로비는 비워 두고 사용자가 현장에서 추가/수정한다.
 * 이전 프리셋(inha_60th, inha_univ_stn)은 새로 넣지 않고, 이미 있는 행은 지우지 않는다(체크리스트·건물 목록에서만 숨김).
 */
public final class Presets {
    private Presets() {}

    public static final String[][] BUILDINGS = {
            {"bupyeong_stn", "부평역"},                     // train
            {"dongam_stn", "동암역"},                       // train
            {"baegun_stn", "백운역"},                       // val
            {"ganseok_stn", "간석역"},                      // test_external(고정)
            {"dev_home", "개발 테스트(집) — 연구 데이터 아님"}, // split_role=dev (고급 화면에서만 사용)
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
