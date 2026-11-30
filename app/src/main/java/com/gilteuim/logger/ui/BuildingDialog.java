package com.gilteuim.logger.ui;

import android.app.Activity;
import android.view.LayoutInflater;
import android.view.View;

import androidx.appcompat.app.AlertDialog;

import com.gilteuim.logger.R;
import com.gilteuim.logger.data.AppDao;
import com.gilteuim.logger.data.AppDatabase;
import com.gilteuim.logger.data.BuildingEntity;
import com.gilteuim.logger.data.FloorEntity;
import com.gilteuim.logger.data.LobbyEntity;
import com.google.android.material.textfield.TextInputEditText;

import java.util.List;

/** 건물/층/로비 사전 등록·수정 다이얼로그. existing==null 이면 신규. */
final class BuildingDialog {
    private BuildingDialog() {}

    static void show(Activity a, BuildingEntity existing, Runnable onDone) {
        AppDao dao = AppDatabase.get(a).dao();
        View v = LayoutInflater.from(a).inflate(R.layout.dialog_building, null);
        TextInputEditText name = v.findViewById(R.id.dlg_name);
        TextInputEditText floors = v.findViewById(R.id.dlg_floors);
        TextInputEditText lobbies = v.findViewById(R.id.dlg_lobbies);
        if (existing != null) {
            name.setText(existing.name);
            StringBuilder f = new StringBuilder(), l = new StringBuilder();
            for (FloorEntity e : dao.floors(existing.id)) { if (f.length() > 0) f.append(','); f.append(e.label); }
            for (LobbyEntity e : dao.lobbies(existing.id)) { if (l.length() > 0) l.append(','); l.append(e.name); }
            floors.setText(f);
            lobbies.setText(l);
        }
        AlertDialog.Builder b = new AlertDialog.Builder(a).setTitle(R.string.building_dialog_title).setView(v)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, (d, w) -> {
                    String n = String.valueOf(name.getText()).trim();
                    if (n.isEmpty()) return;
                    long id;
                    if (existing == null) {
                        BuildingEntity e = new BuildingEntity();
                        e.name = n;
                        id = dao.insertBuilding(e);
                        e.id = id;
                        e.code = com.gilteuim.logger.core.SplitRole.customCode(id);
                        dao.updateBuilding(e);
                    } else {
                        existing.name = n;
                        dao.updateBuilding(existing);
                        id = existing.id;
                        dao.deleteFloors(id);
                        dao.deleteLobbies(id);
                    }
                    for (String s : split(String.valueOf(floors.getText()))) {
                        FloorEntity f = new FloorEntity(); f.buildingId = id; f.label = s; dao.insertFloor(f);
                    }
                    for (String s : split(String.valueOf(lobbies.getText()))) {
                        LobbyEntity l = new LobbyEntity(); l.buildingId = id; l.floorLabel = ""; l.name = s; dao.insertLobby(l);
                    }
                    onDone.run();
                });
        b.show();
    }

    static String[] split(String s) {
        if (s.trim().isEmpty()) return new String[0];
        String[] p = s.split(",");
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (String x : p) if (!x.trim().isEmpty()) out.add(x.trim());
        return out.toArray(new String[0]);
    }
}
