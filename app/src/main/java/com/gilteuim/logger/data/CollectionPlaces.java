package com.gilteuim.logger.data;

import com.gilteuim.logger.core.RoutePlan;
import com.gilteuim.logger.core.SplitRole;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 체크리스트에서 직접 등록하는 장소. 기존 건물 사전과 같은 행과 코드를 사용한다. */
public final class CollectionPlaces {
    private CollectionPlaces() {}

    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cf}\\p{Cc}]");

    // analysis/buildings.py:_match_building_token의 공백·구분자 규칙. 중복 검사용 NFKC와 구별한다.
    private static final String SPACE = "\\p{Z}\\t-\\r\\x1c-\\x1f\\x85";
    private static final Pattern COMPACT = Pattern.compile("[" + SPACE + "_-]+");
    private static final Pattern GANSEOK_TOKEN = Pattern.compile("(^|[" + SPACE + "_/(),·-])간석($|[" + SPACE + "_/(),·-])");
    private static final Pattern GANSEOK_EXIT = Pattern.compile("간석(?:[동서남북]광장|[남북]부|(?:\\p{Nd}+번)?출구)");
    private static final Pattern BAEGUN = Pattern.compile(
            "백운역?(?:[동서남북]광장|[남북]부|(?:\\p{Nd}+번)?출구)?|baegun(?:(?:station|stn)(?:exit\\p{Nd}+)?)?");

    /** 분석기가 사용자 장소 이름을 학습용이 아닌 기본 역으로 인식하면 해당 카드를 안내한다. */
    public static RoutePlan.Station requiredStation(String name) {
        if (name == null) return null;
        String compact = COMPACT.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("");
        if (compact.equals("b") || compact.equals("간석") || compact.contains("ganseok")
                || compact.contains("간석역") || GANSEOK_TOKEN.matcher(name).find()
                || GANSEOK_EXIT.matcher(compact).matches()) {
            return RoutePlan.byCode("ganseok_stn");
        }
        return BAEGUN.matcher(compact).matches() ? RoutePlan.byCode("baegun_stn") : null;
    }

    public static String clean(String name) {
        if (name == null) return "";
        String spaced = SPACES.matcher(name).replaceAll(" ");
        return INVISIBLE.matcher(spaced).replaceAll("").trim();
    }

    private static String key(String name) {
        return Normalizer.normalize(clean(name), Normalizer.Form.NFKC)
                .replace(" ", "").toLowerCase(Locale.ROOT);
    }

    public static boolean taken(String name, List<BuildingEntity> buildings) {
        String k = key(name);
        for (RoutePlan.Station station : RoutePlan.STATIONS) {
            if (key(station.name).equals(k)) return true;
        }
        for (BuildingEntity b : buildings) {
            if (key(b.name).equals(k)) return true;
        }
        return false;
    }

    public static boolean isCustom(BuildingEntity b) {
        // 고급 화면은 코드가 없던 버전의 사용자 건물도 행 ID로 내보낸다.
        return b != null && b.id > 0 && (b.code == null || SplitRole.customCode(b.id).equals(b.code));
    }

    /** 이름 검사와 행 ID 기반 코드 확정을 한 트랜잭션으로 묶는다. 기본 역 전용 또는 중복이면 null. */
    public static BuildingEntity add(AppDatabase db, String input) {
        String name = clean(input);
        if (name.isEmpty()) throw new IllegalArgumentException("Empty place name");
        return db.runInTransaction(() -> {
            AppDao dao = db.dao();
            if (requiredStation(name) != null || taken(name, dao.buildings())) return null;
            BuildingEntity b = new BuildingEntity();
            b.name = name;
            b.id = dao.insertBuilding(b);
            b.code = SplitRole.customCode(b.id);
            dao.updateBuilding(b);
            return b;
        });
    }
}
