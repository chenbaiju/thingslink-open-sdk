package io.thingslink.sdk.openapi.model;

/**
 * 设备逐次独立事件级别枚举（严格对齐平台开放契约）。
 */
public enum EventLevel {
    /** 普通运行信息事件。 */
    INFO,
    /** 业务成功确认事件。 */
    SUCCESS,
    /** 预警级异常事件。 */
    WARNING,
    /** 错误或故障告警事件。 */
    ERROR
}
