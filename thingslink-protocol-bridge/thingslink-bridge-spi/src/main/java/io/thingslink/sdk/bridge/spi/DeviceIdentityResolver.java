package io.thingslink.sdk.bridge.spi;

import java.util.Optional;

/**
 * 存量硬件原始标识（如 IMEI / MAC / Modbus 从站号）到 ThingsLink 设备接入凭据的映射解析器。
 *
 * <p>严禁信任硬件原始报文中自报的 {@code tenantId} 或 {@code projectId}；
 * 所有归属与设备令牌必须由桥接侧受控配置或安全存储显式解析。
 */
public interface DeviceIdentityResolver {

    /**
     * 解析后的 ThingsLink 设备连接身份材料。
     *
     * @param projectKey    项目公开协议键
     * @param projectSecret 项目连接秘密（v2 认证密码，已脱敏 {@code toString}）
     * @param deviceKey     设备协议键
     * @param accessToken   设备访问令牌（已脱敏 {@code toString}）
     * @param modelVersion  设备绑定的物模型语义版本号（如 {@code 1.0.0}）
     */
    record ResolvedDeviceIdentity(
            String projectKey,
            String projectSecret,
            String deviceKey,
            String accessToken,
            String modelVersion) {

        /**
         * 脱敏文本表示，严禁泄露连接密钥与设备令牌。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "ResolvedDeviceIdentity[projectKey=" + projectKey + ", deviceKey=" + deviceKey
                    + ", modelVersion=" + modelVersion + ", secrets=[REDACTED]]";
        }
    }

    /**
     * 按存量硬件原始标识解析对应的 ThingsLink 设备凭据。
     *
     * @param rawDeviceId 原始硬件标识
     * @return 已授权设备身份，未登记设备返回空（触发 fail-closed 拒绝）
     */
    Optional<ResolvedDeviceIdentity> resolve(String rawDeviceId);
}
