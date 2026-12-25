package io.thingslink.sdk.openapi.model;

/**
 * 设备接入形态枚举。
 */
public enum DeviceKind {
    /** 直连设备，独立持有 MQTT 接入凭据。 */
    DIRECT,
    /** 网关设备，可挂载并代报下属子设备。 */
    GATEWAY,
    /** 子设备，无独立 MQTT 凭据，必须经由网关接入。 */
    SUB_DEVICE
}
