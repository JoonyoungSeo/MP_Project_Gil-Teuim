package com.gilteuim.logger.core;

import java.nio.charset.StandardCharsets;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** BSSID → HMAC-SHA256(설치별 고정 키) 16진수 앞 24자. 원 BSSID 는 내보내지 않는다. */
public final class ApIdHasher {
    private final SecretKeySpec key;

    public ApIdHasher(byte[] secret) { this.key = new SecretKeySpec(secret, "HmacSHA256"); }

    public String hash(String bssid) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            byte[] d = mac.doFinal(bssid.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(24);
            for (int i = 0; i < 12; i++) sb.append(String.format("%02x", d[i]));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
