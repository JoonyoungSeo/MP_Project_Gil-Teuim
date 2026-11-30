package com.gilteuim.logger.collect;

import com.gilteuim.logger.core.SplitRole;
import com.gilteuim.logger.core.TimeConv;
import com.gilteuim.logger.data.SessionEntity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * session.json 이 없거나 읽을 수 없을 때(시작 직후 초기 쓰기 실패 + 프로세스 종료 등) Room 에 남은 값으로
 * 필수 키를 갖춘 메타데이터를 재구성한다. 복원할 수 없는 값은 null/빈 값으로 두고 unavailable_fields 에 명시한다.
 */
public final class RecoveredMeta {
    private RecoveredMeta() {}

    public static JSONObject build(SessionEntity s, long endElapsedNs) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("schema_version", 1);
        o.put("session_id", s.sessionId);
        o.put("building_id", s.buildingCode != null ? s.buildingCode : SplitRole.customCode(s.buildingId));
        o.put("building_row_id", s.buildingId);
        o.put("split_role", s.splitRole != null ? s.splitRole : SplitRole.TRAIN);
        o.put("building_name", s.buildingName == null ? JSONObject.NULL : s.buildingName);
        o.put("start_floor", s.startFloor == null ? "" : s.startFloor);
        o.put("start_lobby", s.startLobby == null ? "" : s.startLobby);
        o.put("carry", s.carry == null ? "" : s.carry);
        o.put("start_kst", TimeConv.kst(s.startWallMs));
        o.put("start_wall_ms", s.startWallMs);
        o.put("start_elapsed_ns", s.startElapsedNs);
        o.put("end_elapsed_ns", endElapsedNs);
        o.put("end_status", "aborted");
        o.put("reduced_mode_no_wifi", s.reducedMode);
        // 초기 session.json 에만 있던 값: 복원 불가 → 명시적으로 표시
        o.put("device", new JSONObject());
        o.put("sensors", new JSONArray());
        o.put("wake_lock_used", JSONObject.NULL);
        o.put("permissions", new JSONObject());
        o.put("max_report_latency_us", JSONObject.NULL);
        o.put("metadata_reconstructed", true);
        o.put("unavailable_fields", new JSONArray().put("device").put("sensors").put("wake_lock_used")
                .put("permissions").put("max_report_latency_us").put("foreground_service"));
        o.put("label_input_time_note", "라벨 입력(버튼) 시각은 분석 특징에서 제외한다.");
        return o;
    }
}
