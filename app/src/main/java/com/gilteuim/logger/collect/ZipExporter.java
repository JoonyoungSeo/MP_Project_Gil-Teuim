package com.gilteuim.logger.collect;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 세션 폴더(들) → ZIP. 엔트리 경로: &lt;session_id&gt;/&lt;file&gt;. 원본 녹음·AP 키는 포함되지 않는다. */
public final class ZipExporter {
    private ZipExporter() {}

    private static final String[] FILES = {"session.json", "sensors.csv", "wifi.csv", "scans.csv", "events.csv"};

    /**
     * 필수 파일(session.json, sensors/wifi/scans/events.csv)이 하나라도 없으면(예: 내보내는 도중 세션 삭제)
     * 내보내기 전체를 실패로 처리하고 부분 출력은 지운다.
     */
    public static void zip(File[] sessionDirs, File out) throws IOException {
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        for (File d : sessionDirs) {
            for (String name : FILES) {
                if (!new File(d, name).isFile()) throw new IOException("필수 파일 없음: " + d.getName() + "/" + name);
            }
        }
        File tmp = new File(out.getPath() + ".part");
        boolean ok = false;
        try {
            try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(tmp))) {
                byte[] buf = new byte[1 << 16];
                for (File d : sessionDirs) {
                    for (String name : FILES) {
                        File f = new File(d, name);
                        z.putNextEntry(new ZipEntry(d.getName() + "/" + name));
                        try (InputStream in = new FileInputStream(f)) { // 도중에 사라지면 FileNotFoundException → 실패
                            int n;
                            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
                        }
                        z.closeEntry();
                    }
                }
            }
            if (out.exists() && !out.delete()) throw new IOException("기존 ZIP 을 교체할 수 없음");
            if (!tmp.renameTo(out)) throw new IOException("ZIP 이름 변경 실패");
            ok = true;
        } finally {
            if (!ok) tmp.delete();
        }
    }
}
