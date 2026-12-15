package vault;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/** App password: only a salted PBKDF2 hash is stored (in the settings file), never the password itself. */
public class Security {
    private static final int ITERATIONS = 210_000;

    public static boolean isEnabled() { return !Config.get("lock.hash", "").isEmpty(); }

    public static void setPassword(String pw) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        Config.put("lock.salt", Base64.getEncoder().encodeToString(salt));
        Config.put("lock.hash", Base64.getEncoder().encodeToString(hash(pw, salt)));
    }

    public static boolean verify(String pw) {
        String h = Config.get("lock.hash", ""), s = Config.get("lock.salt", "");
        if (h.isEmpty()) return true;       // no password set
        if (s.isEmpty()) return false;
        try {
            return MessageDigest.isEqual(Base64.getDecoder().decode(h),
                    hash(pw, Base64.getDecoder().decode(s)));
        } catch (Exception e) { return false; }
    }

    public static void clear() {
        Config.put("lock.hash", "");
        Config.put("lock.salt", "");
    }

    private static byte[] hash(String pw, byte[] salt) {
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                    .generateSecret(new PBEKeySpec(pw.toCharArray(), salt, ITERATIONS, 256)).getEncoded();
        } catch (Exception e) { throw new IllegalStateException(e); }
    }
}