package io.thingslink.sdk.openapi.model;

/**
 * 设备接入传输协议枚举（对齐设备接入配置开放契约）。
 */
public enum DeviceAccessProtocol {
    /** MQTT 3.1.1 over TLS / WSS 协议。 */
    MQTT,
    /** HTTP / HTTPS 短连接接入协议。 */
    HTTP,
    /** CoAP 受限网络接入协议。 */
    COAP,
    /** 原始 TCP 长连接接入协议。 */
    TCP
}
