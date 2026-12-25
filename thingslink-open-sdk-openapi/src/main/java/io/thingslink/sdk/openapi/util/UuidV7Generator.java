package io.thingslink.sdk.openapi.util;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * RFC 9562 标准密码学 UUIDv7 生成与协议标识校验工具。
 *
 * <p>随机位严格来自 {@link SecureRandom}，绝不使用固定种子、MAC 地址或设备序列号填充；
 * 同时提供与平台一致的协议路由键正则与语义化版本号校验。
 */
public final class UuidV7Generator {

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final Pattern PROTOCOL_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$");
    private static final Pattern DEVICE_TYPE_KEY_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,63}$");
    private static final Pattern PROPERTY_KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern SEMVER_PATTERN = Pattern.compile("^(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})\\.(?:0|[1-9][0-9]{0,8})$");

    private UuidV7Generator() {
    }

    /**
     * 使用当前系统毫秒时间戳与密码学安全随机源生成标准 UUIDv7。
     *
     * @return 合规 UUIDv7 实例
     */
    public static UUID generate() {
        return generate(System.currentTimeMillis());
    }

    /**
     * 使用指定毫秒时间戳与密码学安全随机源生成标准 UUIDv7。
     *
     * @param epochMillis UTC 毫秒时间戳（非负 48 位）
     * @return 合规 UUIDv7 实例
     */
    public static UUID generate(long epochMillis) {
        if (epochMillis < 0 || (epochMillis >>> 48) != 0) {
            throw new IllegalArgumentException("UUIDv7 时间戳超出 48 位有效范围");
        }
        byte[] randomBytes = new byte[10];
        SECURE_RANDOM.nextBytes(randomBytes);

        long msb = (epochMillis & 0xFFFF_FFFF_FFFFL) << 16;
        msb |= 0x7000L; // 版本 7
        msb |= ((randomBytes[0] & 0x0FL) << 8) | (randomBytes[1] & 0xFFL);

        long lsb = ((randomBytes[2] & 0x3FL) | 0x80L) << 56; // 变体 2 (RFC 4122/9562)
        for (int i = 3; i < 10; i++) {
            lsb |= (randomBytes[i] & 0xFFL) << ((9 - i) * 8);
        }
        return new UUID(msb, lsb);
    }

    /**
     * 校验给定 UUID 是否为标准版本 7 且变体 2。
     *
     * @param uuid 待校验 UUID
     * @return 合法返回 true
     */
    public static boolean isValidUuidV7(UUID uuid) {
        return uuid != null && uuid.version() == 7 && uuid.variant() == 2;
    }

    /**
     * 校验字符串是否为规范小写 UUIDv7 文本。
     *
     * @param text 待校验字符串
     * @return 合法返回 true
     */
    public static boolean isValidUuidV7(String text) {
        if (text == null || text.length() != 36) {
            return false;
        }
        try {
            UUID parsed = UUID.fromString(text);
            return isValidUuidV7(parsed) && parsed.toString().equals(text);
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * 从标准 UUIDv7 中提取内嵌的 UTC 毫秒时间戳。
     *
     * @param uuid 合法 UUIDv7
     * @return 内嵌 UTC 时刻
     */
    public static Instant extractTimestamp(UUID uuid) {
        if (!isValidUuidV7(uuid)) {
            throw new IllegalArgumentException("输入不是合法 UUIDv7");
        }
        long epochMillis = uuid.getMostSignificantBits() >>> 16;
        return Instant.ofEpochMilli(epochMillis);
    }

    /**
     * 校验协议路由键（projectKey / deviceKey / productKey / eventKey）是否符合平台字符集规则。
     *
     * @param key  待校验键名
     * @param name 错误提示字段名
     * @return 校验通过的原键名
     */
    public static String requireProtocolKey(String key, String name) {
        if (key == null || !PROTOCOL_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException(name + " 不符合平台协议键格式（^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$）");
        }
        return key;
    }

    /**
     * 校验设备类型标识键是否符合平台字符集规则（{@code ^[a-z][a-z0-9_]{0,63}$}）。
     *
     * @param key  待校验设备类型键
     * @param name 错误提示字段名
     * @return 校验通过的原键名
     */
    public static String requireDeviceTypeKey(String key, String name) {
        if (key == null || !DEVICE_TYPE_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException(name + " 不符合平台设备类型键格式（^[a-z][a-z0-9_]{0,63}$）");
        }
        return key;
    }

    /**
     * 校验属性键、事件键或命令键是否符合平台字符集规则。
     *
     * @param key  待校验键名
     * @param name 错误提示字段名
     * @return 校验通过的原键名
     */
    public static String requireMemberKey(String key, String name) {
        if (key == null || !PROPERTY_KEY_PATTERN.matcher(key).matches()) {
            throw new IllegalArgumentException(name + " 不符合平台成员键格式（^[A-Za-z0-9_-]{1,64}$）");
        }
        return key;
    }

    /**
     * 校验物模型语义化版本号格式。
     *
     * @param version 版本号文本（例如 1.0.0）
     * @return 校验通过的原版本号
     */
    public static String requireSemVer(String version) {
        if (version == null || !SEMVER_PATTERN.matcher(version).matches()) {
            throw new IllegalArgumentException("物模型版本号格式不合法，须为无前导零的三段语义化版本（例如 1.0.0）");
        }
        return version;
    }
}
