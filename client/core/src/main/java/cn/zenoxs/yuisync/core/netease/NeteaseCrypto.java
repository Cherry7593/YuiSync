package cn.zenoxs.yuisync.core.netease;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 网易云社区 Web/EAPI 加密（与开源社区方案一致）：
 * <ul>
 *   <li>weapi：两次 AES-128-CBC（预置密钥 + 16 位随机密钥）+ 随机密钥逆序后 RSA 无填充加密；</li>
 *   <li>eapi：{@code url-36cd479b6b5-json-36cd479b6b5-md5} 拼接后 AES-128-ECB，大写十六进制。</li>
 * </ul>
 */
public final class NeteaseCrypto {
    static final String PRESET_KEY = "0CoJUm6Qyw8W8jud";
    static final String IV = "0102030405060708";
    static final String EAPI_KEY = "e82ckenh8dichen8";
    static final BigInteger MODULUS = new BigInteger(
            "00e0b509f6259df8642dbc35662901477df22677ec152b5ff68ace615bb7b725152b3ab17a876aea8a5aa76d2e417629ec4ee341f56135fccf695280104e0312ecbda92557c93870114af6c9d05c4f7f0c3685b7a46bee255932575cce10b424d813cfe4875d3e82047b97ddef52741d546b8e289dc6935b3ece0462db0a22b8e7",
            16);
    static final BigInteger EXPONENT = BigInteger.valueOf(0x10001);
    private static final String BASE62 = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String SEP = "-36cd479b6b5-";

    private NeteaseCrypto() {
    }

    public record Weapi(String params, String encSecKey) {
    }

    public static String randomSecretKey() {
        StringBuilder sb = new StringBuilder(16);
        for (int i = 0; i < 16; i++) sb.append(BASE62.charAt(RANDOM.nextInt(BASE62.length())));
        return sb.toString();
    }

    public static Weapi weapi(String json, String secretKey) {
        String first = Base64.getEncoder().encodeToString(aesCbc(json.getBytes(StandardCharsets.UTF_8), PRESET_KEY));
        String params = Base64.getEncoder().encodeToString(aesCbc(first.getBytes(StandardCharsets.UTF_8), secretKey));
        return new Weapi(params, rsa(new StringBuilder(secretKey).reverse().toString()));
    }

    /** RSA 无填充：明文按大端整数直接模幂，结果补零到 256 位十六进制。 */
    static String rsa(String text) {
        BigInteger m = new BigInteger(1, text.getBytes(StandardCharsets.UTF_8));
        String hex = m.modPow(EXPONENT, MODULUS).toString(16);
        return "0".repeat(Math.max(0, 256 - hex.length())) + hex;
    }

    /** eapi 加密；{@code apiPath} 形如 {@code /api/song/enhance/player/url/v1}。 */
    public static String eapi(String apiPath, String json) {
        String digest = md5Hex("nobody" + apiPath + "use" + json + "md5forencrypt");
        String data = apiPath + SEP + json + SEP + digest;
        return HexFormat.of().formatHex(aesEcb(data.getBytes(StandardCharsets.UTF_8), true)).toUpperCase(Locale.ROOT);
    }

    /** eapi 解密（Mock 服务端 / 诊断用），返回 {apiPath, json}。 */
    public static String[] eapiDecrypt(String hexParams) {
        byte[] plain = aesEcb(HexFormat.of().parseHex(hexParams.toLowerCase(Locale.ROOT)), false);
        String s = new String(plain, StandardCharsets.UTF_8);
        String[] parts = s.split(SEP, -1);
        if (parts.length != 3) throw new IllegalArgumentException("eapi 负载格式错误");
        if (!md5Hex("nobody" + parts[0] + "use" + parts[1] + "md5forencrypt").equals(parts[2])) {
            throw new IllegalArgumentException("eapi 签名不匹配");
        }
        return new String[]{parts[0], parts[1]};
    }

    /** weapi 解密（Mock 服务端用，需要已知随机密钥）。 */
    public static String weapiDecrypt(String params, String secretKey) {
        byte[] first = aesCbcDecrypt(Base64.getDecoder().decode(params), secretKey);
        byte[] plain = aesCbcDecrypt(Base64.getDecoder().decode(new String(first, StandardCharsets.UTF_8)), PRESET_KEY);
        return new String(plain, StandardCharsets.UTF_8);
    }

    static String md5Hex(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] aesCbc(byte[] data, String key) {
        return cbc(Cipher.ENCRYPT_MODE, data, key);
    }

    private static byte[] aesCbcDecrypt(byte[] data, String key) {
        return cbc(Cipher.DECRYPT_MODE, data, key);
    }

    private static byte[] cbc(int mode, byte[] data, String key) {
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(mode, new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "AES"),
                    new IvParameterSpec(IV.getBytes(StandardCharsets.UTF_8)));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES 加密失败", e);
        }
    }

    private static byte[] aesEcb(byte[] data, boolean encrypt) {
        try {
            Cipher c = Cipher.getInstance("AES/ECB/PKCS5Padding");
            c.init(encrypt ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE,
                    new SecretKeySpec(EAPI_KEY.getBytes(StandardCharsets.UTF_8), "AES"));
            return c.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES 加密失败", e);
        }
    }
}
