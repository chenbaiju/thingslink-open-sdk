package io.thingslink.sdk.openapi.model;

/**
 * 物模型属性数据流向枚举（对齐平台 {@code accessType} 契约）。
 */
public enum PropertyDirection {
    /** 未指定流向（兼容平台默认枚举项）。 */
    UNDEFINED,
    /** 设备周期或触发上报的属性。 */
    REPORT,
    /** 云端向设备下发的期望控制属性。 */
    DOWNLINK,
    /** 设备与云端双向共享属性。 */
    SHARED,
    /** 仅云端侧维护的私有业务属性。 */
    CLOUD_PRIVATE
}
