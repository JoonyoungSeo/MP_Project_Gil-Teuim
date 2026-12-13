package com.gilteuim.logger.data;

import androidx.room.Entity;
import androidx.room.Index;
import androidx.room.PrimaryKey;

import com.gilteuim.logger.core.EventRevisions;

/** 수정 시 행을 덮어쓰지 않고 revision 이 증가한 새 행을 추가한다. kind='deleted' 는 삭제 표식(tombstone). */
@Entity(tableName = "event", indices = {@Index("sessionId"), @Index(value = {"eventId", "revision"}, unique = true)})
public class EventEntity implements EventRevisions.Rev {
    @PrimaryKey(autoGenerate = true) public long rowId;
    public String eventId;
    public String sessionId;
    public int revision;
    public String kind;      // elevator/escalator/stairs/wait/pass/ordinary/deleted
    public long tStartNs;
    public long tEndNs;      // -1 = 진행 중
    public String fromFloor = "", toFloor = "", fromLobby = "", toLobby = "";
    public String carry = "", direction = "";
    public String source = "button"; // button / sync_audio_edit / edit
    public int uncertaintyMs;

    @Override public String eventId() { return eventId; }
    @Override public int revision() { return revision; }

    /**
     * 되돌리기용 삭제 표식: 원본 행은 그대로 두고 revision+1, kind=deleted 인 새 행을 만든다
     * (events.csv 포맷·revision 연속성 규칙 불변). 아직 열려 있던 이벤트는 끝 시각을 채워 유효한 행으로 만든다.
     */
    public EventEntity tombstone(long nowNs) {
        EventEntity t = copy();
        t.rowId = 0;
        t.revision = revision + 1;
        t.kind = "deleted";
        t.source = "button";
        if (t.tEndNs < 0) t.tEndNs = Math.max(nowNs, t.tStartNs);
        return t;
    }

    public EventEntity copy() {
        EventEntity e = new EventEntity();
        e.eventId = eventId; e.sessionId = sessionId; e.revision = revision; e.kind = kind;
        e.tStartNs = tStartNs; e.tEndNs = tEndNs; e.fromFloor = fromFloor; e.toFloor = toFloor;
        e.fromLobby = fromLobby; e.toLobby = toLobby; e.carry = carry; e.direction = direction;
        e.source = source; e.uncertaintyMs = uncertaintyMs;
        return e;
    }
}
