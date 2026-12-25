package io.thingslink.sdk.openapi.util;

import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

/**
 * 公开设备 App MQTT 主题定位符编解码器（{@code tlv1_<22字符Base64URL>}）。
 *
 * <p>与平台 {@code DeviceMqttViewLocator} 保持字节级一致；定位符仅用于构造项目 App MQTT
 * 订阅主题中的设备路由段，不是鉴权令牌。
 */
public final class DeviceMqttViewLocatorCodec {

    private static final String PREFIX = "tlv1_";

    private DeviceMqttViewLocatorCodec() {
    }

    /**
     * 将设备 UUID 编码为 27 字符规范定位符。
     *
     * @param deviceId 设备 UUID
     * @return 规范公开定位符
     */
    public static String encode(UUID deviceId) {
        if (deviceId == null) {
            throw new IllegalArgumentException("设备标识不能为空");
        }
        byte[] bytes = ByteBuffer.allocate(16)
                .putLong(deviceId.getMostSignificantBits())
                .putLong(deviceId.getLeastSignificantBits())
                .array();
        return PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 严格解码规范公开定位符，拒绝非规范填充别名与非法路径片段。
     *
     * @param token 公开设备定位符
     * @return 解码后的设备 UUID，非法时返回空
     */
    public static Optional<UUID> decode(String token) {
        if (token == null || !token.matches("^tlv1_[A-Za-z0-9_-]{22}$")) {
            return Optional.empty();
        }
        byte[] bytes = Base64.getUrlDecoder().decode(token.substring(PREFIX.length()));
        if (bytes.length != 16) {
            return Optional.empty();
        }
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        UUID decoded = new UUID(buffer.getLong(), buffer.getLong());
        return encode(decoded).equals(token) ? Optional.of(decoded) : Optional.empty();
    }
}
