package io.thingslink.sdk.openapi.error;

/**
 * ThingsLink 平台公网 SaaS 公开接口常见稳定错误码常量。
 */
public final class ThingsLinkErrorCodes {

    /** 参数或封闭输入校验失败。 */
    public static final int INVALID_PARAMETER = 10001;
    /** 目标资源不存在或无跨项目可见性。 */
    public static final int RESOURCE_NOT_FOUND = 10004;
    /** 幂等键语义冲突或乐观锁版本冲突。 */
    public static final int IDEMPOTENCY_CONFLICT = 10009;
    /** 同幂等键请求正在处理中，应查询确认而非重发写请求。 */
    public static final int IDEMPOTENCY_IN_PROGRESS = 10010;
    /** 同幂等键历史墓碑已存在或原记录已按保留期清理。 */
    public static final int IDEMPOTENCY_TOMBSTONE = 10014;
    /** 触发短窗速率或 UTC 日额度限流，需结合 Retry-After 退避。 */
    public static final int RATE_OR_DAILY_QUOTA_EXCEEDED = 10029;
    /** 项目设备数量达到当前订阅套餐或按量上限。 */
    public static final int DEVICE_QUOTA_EXCEEDED = 30035;
    /** 上行消息重放语义不一致冲突。 */
    public static final int UPLINK_REPLAY_SEMANTIC_CONFLICT = 30059;
    /** 事件或物模型业务契约校验拒绝。 */
    public static final int EVENT_CONTRACT_REJECTED = 30070;
    /** 事件或上行额度受限（HARD_LIMIT / DEGRADED / 零额度）。 */
    public static final int UPLINK_QUOTA_REJECTED = 30071;
    /** 历史保留窗口不可用。 */
    public static final int HISTORY_RETENTION_UNAVAILABLE = 50048;
    /** 当前订阅套餐未包含该商业能力（如 FREE 档未含 OPEN_API）或按量钱包权限受限。 */
    public static final int COMMERCIAL_CAPABILITY_REQUIRED = 50062;
    /** 按量钱包欠费停服或项目用量已暂停。 */
    public static final int USAGE_PAUSED = 50067;
    /** 开放集成管理权限不足。 */
    public static final int INTEGRATION_MANAGE_FORBIDDEN = 80001;
    /** 开放集成能力未启用。 */
    public static final int INTEGRATION_NOT_ENABLED = 80002;
    /** 开放 API 路由未知或目标设备越出白名单范围。 */
    public static final int OPEN_API_SCOPE_OR_ROUTE_DENIED = 80004;
    /** 实时连接或票据容量配额拒绝。 */
    public static final int REALTIME_CAPACITY_EXCEEDED = 80005;
    /** 实时票据或调用身份已失效。 */
    public static final int REALTIME_CREDENTIAL_INVALID = 80006;
    /** 实时租约或依赖通道暂时不可用。 */
    public static final int REALTIME_LEASE_UNAVAILABLE = 80007;

    private ThingsLinkErrorCodes() {
    }
}
