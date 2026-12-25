package io.thingslink.sdk.openapi.model;

/**
 * 不可变物模型版本发布的语义化变更级别枚举。
 */
public enum ThingModelChangeLevel {
    /** 修订级兼容变更（如文案或描述修正）。 */
    PATCH,
    /** 次版本向后兼容增量变更（如新增属性/事件/命令）。 */
    MINOR,
    /** 主版本不兼容结构变更。 */
    MAJOR
}
