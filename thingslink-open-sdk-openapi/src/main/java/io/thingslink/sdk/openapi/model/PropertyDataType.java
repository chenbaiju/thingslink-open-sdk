package io.thingslink.sdk.openapi.model;

/**
 * 物模型属性与事件参数支持的数据类型枚举（严格对齐平台开放契约）。
 */
public enum PropertyDataType {
    /** 精确数值（整型或浮点）。 */
    NUMBER,
    /** UTF-8 文本。 */
    TEXT,
    /** 布尔开关量。 */
    SWITCH,
    /** 有限离散枚举值。 */
    ENUM,
    /** 复合结构对象。 */
    OBJECT,
    /** 同构或复合列表。 */
    LIST,
    /** 每日单时刻定时器。 */
    DAILY_TIMER,
    /** 每日多时刻定时器列表。 */
    DAILY_TIMER_LIST,
    /** 每日时间段定时器。 */
    DAILY_TIMER_RANGE,
    /** 每日时间段定时器列表。 */
    DAILY_TIMER_RANGE_LIST,
    /** 每日定长运行时长定时器。 */
    DAILY_TIMER_DURATION,
    /** 每日定长运行时长定时器列表。 */
    DAILY_TIMER_DURATION_LIST,
    /** 每日周期循环间隔定时器。 */
    DAILY_TIMER_INTERVAL,
    /** 每日周期循环间隔定时器列表。 */
    DAILY_TIMER_INTERVAL_LIST
}
