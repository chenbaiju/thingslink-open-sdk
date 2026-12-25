package io.thingslink.sdk.device;

/**
 * ThingsLink 设备侧 MQTT 3.1.1 CONNECT 认证模式枚举。
 */
public enum MqttAuthMode {

    /**
     * v2 连接令牌认证（平台推荐默认，与控制台 4 字段连接页一致）：
     * {@code Username = accessToken}，{@code Password = projectSecret/projectKey}。
     */
    V2_TOKEN,

    /**
     * 经典两段用户名认证（向后兼容）：
     * {@code Username = {projectKey}/{deviceKey}}，{@code Password = accessToken}。
     */
    LEGACY_COMPOSITE
}
