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

    public static void zip(File[] sessionDirs, File out) throws IOException {
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        try (ZipOutputStream z = new ZipOutputStream(new FileOutputStream(out))) {
            byte[] buf = new byte[1 << 16];
            for (File d : sessionDirs) {
                for (String name : FILES) {
                    File f = new File(d, name);
                    if (!f.isFile()) continue;
                    z.putNextEntry(new ZipEntry(d.getName() + "/" + name));
                    try (InputStream in = new FileInputStream(f)) {
                        int n;
                        while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
                    }
                    z.closeEntry();
                }
            }
        }
    }
}
