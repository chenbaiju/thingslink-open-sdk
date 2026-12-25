package io.thingslink.sdk.openapi.model;

/**
 * 设备通信与联网方式枚举（严格对齐平台开放契约）。
 */
public enum NetworkType {
    /** Wi-Fi 无线局域网。 */
    WIFI,
    /** 有线以太网。 */
    ETHERNET,
    /** 2G 蜂窝网络。 */
    CELLULAR_2G,
    /** 3G 蜂窝网络。 */
    CELLULAR_3G,
    /** 4G 蜂窝网络。 */
    CELLULAR_4G,
    /** 5G 蜂窝网络。 */
    CELLULAR_5G,
    /** NB-IoT 窄带蜂窝网络。 */
    NB_IOT,
    /** 低功耗蓝牙（BLE）。 */
    BLE,
    /** Zigbee 近距传感网。 */
    ZIGBEE,
    /** LoRa 远距低功耗通信。 */
    LORA,
    /** RS-485 工业总线。 */
    RS485,
    /** RS-232 串行接口。 */
    RS232,
    /** RS-422 差分串行接口。 */
    RS422,
    /** 其他自定义通信方式。 */
    OTHER
}
