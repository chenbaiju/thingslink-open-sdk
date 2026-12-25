package io.thingslink.sdk.openapi.model;

/**
 * 设备报文载荷协议枚举（必须与设备分类兼容矩阵匹配）。
 */
public enum PayloadProtocol {
    /** ThingsLink 标准 JSON 物模型协议（直连设备或子设备）。 */
    STANDARD,
    /** Modbus RTU 透传协议。 */
    MODBUS_RTU_PASSTHROUGH,
    /** Modbus TCP 透传协议。 */
    MODBUS_TCP_PASSTHROUGH,
    /** ThingsLink 标准网关协议。 */
    STANDARD_GATEWAY,
    /** 云端解码 Modbus RTU 网关协议。 */
    MODBUS_RTU_CLOUD_GATEWAY,
    /** 边缘侧解码 Modbus RTU 网关协议。 */
    EDGE_MODBUS_RTU_GATEWAY,
    /** 其他直连自定义协议。 */
    OTHER,
    /** 其他自定义网关协议。 */
    CUSTOM_GATEWAY
}
