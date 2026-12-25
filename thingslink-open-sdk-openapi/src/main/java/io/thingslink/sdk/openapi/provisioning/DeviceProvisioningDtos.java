package io.thingslink.sdk.openapi.provisioning;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 设备侧公开动态注册、动态取证、运行日志与认证授时 DTO 集合。
 */
public final class DeviceProvisioningDtos {

    private DeviceProvisioningDtos() {
    }

    /**
     * 一型一密设备动态注册请求（{@code POST /api/v1/emqx/register}）。
     *
     * @param projectKey    项目公开协议键
     * @param productKey    公开产品识别键
     * @param productSecret 一型一密注册密钥（32..512 字符）
     * @param deviceKey     设备协议键
     */
    public record DeviceRegistrationRequest(
            String projectKey,
            String productKey,
            String productSecret,
            String deviceKey) {

        /**
         * 脱敏文本表示，严禁泄露产品注册密钥。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "DeviceRegistrationRequest[projectKey=" + projectKey
                    + ", productKey=" + productKey + ", deviceKey=" + deviceKey
                    + ", productSecret=[REDACTED]]";
        }
    }

    /**
     * 按产品识别码（Product Identifier）一型一密动态注册请求（{@code POST /api/v1/emqx/register-by-product-identifier}）。
     *
     * @param projectKey        项目公开协议键
     * @param productIdentifier 授权产品识别码（例如 {@code vendor.model-a}）
     * @param productSecret     一型一密注册密钥（32..512 字符）
     * @param deviceKey         设备协议键
     */
    public record ProductIdentifierRegistrationRequest(
            String projectKey,
            String productIdentifier,
            String productSecret,
            String deviceKey) {

        /**
         * 脱敏文本表示，严禁泄露产品注册密钥。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "ProductIdentifierRegistrationRequest[projectKey=" + projectKey
                    + ", productIdentifier=" + productIdentifier + ", deviceKey=" + deviceKey
                    + ", productSecret=[REDACTED]]";
        }
    }

    /**
     * 一型一密动态注册成功响应（HTTP 201，含一次性设备令牌）。
     *
     * @param deviceId    平台分配的设备 ID
     * @param deviceKey   设备协议键
     * @param accessToken 仅本次响应可见的设备访问令牌（严禁日志输出）
     */
    public record DeviceRegistrationResponse(
            UUID deviceId,
            String deviceKey,
            String accessToken) {

        /**
         * 脱敏文本表示，严禁泄露设备令牌。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "DeviceRegistrationResponse[deviceId=" + deviceId
                    + ", deviceKey=" + deviceKey + ", accessToken=[REDACTED]]";
        }
    }

    /**
     * {@code Project-Key} 动态取证请求（{@code POST /device/v1/certificate}）。
     *
     * @param deviceKey         设备唯一协议键
     * @param typeKey           设备类型键（与 {@code productIdentifier} 互斥）
     * @param productIdentifier 已授权产品识别码（与 {@code typeKey} 互斥）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeviceCertificateRequest(
            @JsonProperty("device_key") String deviceKey,
            @JsonProperty("type_key") String typeKey,
            @JsonProperty("product_identifier") String productIdentifier) {
    }

    /**
     * 动态取证成功返回的设备凭据对象（对齐 {@code DeviceCertificateDeviceResponse}）。
     *
     * @param id                设备 ID
     * @param name              设备名称
     * @param accessToken       64 位小写 hex 访问令牌
     * @param protocolDeviceKey 设备协议键
     */
    public record DeviceCertificateDevice(
            UUID id,
            String name,
            @JsonProperty("access_token") String accessToken,
            @JsonProperty("protocol_device_key") String protocolDeviceKey) {

        /**
         * 脱敏文本表示，严禁泄露访问令牌。
         *
         * @return 脱敏摘要
         */
        @Override
        public String toString() {
            return "DeviceCertificateDevice[id=" + id + ", name=" + name
                    + ", protocolDeviceKey=" + protocolDeviceKey + ", accessToken=[REDACTED]]";
        }
    }

    /**
     * 动态取证统一响应（对齐 {@code DeviceCertificateResponse}）。
     *
     * @param result  结果标识：1 表示成功，0 表示失败
     * @param message 结果说明
     * @param device  成功时返回的设备凭据（失败时为 null）
     * @param errcode 失败时返回的业务错误码（成功时为 null）
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record DeviceCertificateResponse(
            int result,
            String message,
            DeviceCertificateDevice device,
            Integer errcode) {

        /**
         * 判断本次取证是否成功。
         *
         * @return 成功返回 true
         */
        @JsonIgnore
        public boolean isSuccess() {
            return result == 1 && device != null;
        }
    }

    /**
     * 单条设备运行日志条目（严格闭集对齐服务端 {@code DeviceRuntimeLogRequest.LogEntry} 公开上报契约）。
     *
     * @param sequence   本次启动内严格单调递增非负十进制整数字符串
     * @param uptimeMs   设备启动后的单调运行毫秒数非负十进制整数字符串
     * @param occurredAt 可选设备本地 UTC 时刻
     * @param level      日志级别（DEBUG / INFO / WARN / ERROR）
     * @param component  组件标识（1..32 字符，匹配 {@code ^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$}）
     * @param message    脱敏后的非空白日志正文（UTF-8 长度不超过 1024 字节）
     */
    public record DeviceRuntimeLogEntry(
            String sequence,
            String uptimeMs,
            Instant occurredAt,
            String level,
            String component,
            String message) {

        private static final Pattern NON_NEGATIVE_INT_PATTERN = Pattern.compile("^(?:0|[1-9][0-9]{0,18})$");
        private static final Pattern COMPONENT_PATTERN = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$");
        private static final Set<String> ALLOWED_LEVELS = Set.of("DEBUG", "INFO", "WARN", "ERROR");
        /** 单条运行日志正文 UTF-8 最大字节数。 */
        public static final int MAX_MESSAGE_UTF8_BYTES = 1024;

        /**
         * 紧凑构造器：强校验各字段严格满足平台闭集契约。
         */
        public DeviceRuntimeLogEntry {
            if (sequence == null || !NON_NEGATIVE_INT_PATTERN.matcher(sequence).matches()) {
                throw new IllegalArgumentException("运行日志 sequence 必须为非负十进制整数字符串（最多 19 位）");
            }
            if (uptimeMs == null || !NON_NEGATIVE_INT_PATTERN.matcher(uptimeMs).matches()) {
                throw new IllegalArgumentException("运行日志 uptimeMs 必须为非负十进制整数字符串（最多 19 位）");
            }
            if (level == null || !ALLOWED_LEVELS.contains(level)) {
                throw new IllegalArgumentException("运行日志 level 只能为 DEBUG、INFO、WARN 或 ERROR");
            }
            if (component == null || !COMPONENT_PATTERN.matcher(component).matches()) {
                throw new IllegalArgumentException("运行日志 component 必须匹配 ^[A-Za-z0-9][A-Za-z0-9_.-]{0,31}$");
            }
            if (message == null || message.isBlank()) {
                throw new IllegalArgumentException("运行日志 message 不能为空白");
            }
            if (message.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_UTF8_BYTES) {
                throw new IllegalArgumentException("运行日志 message UTF-8 长度不能超过 1024 字节");
            }
        }

        /**
         * 便捷静态工厂：接受非负 {@code long} 类型的 {@code sequence} 与 {@code uptimeMs} 并转为规范十进制字符串。
         *
         * @param sequence   非负启动内序号
         * @param uptimeMs   非负单调运行毫秒数
         * @param occurredAt 可选设备本地 UTC 时刻
         * @param level      日志级别（DEBUG / INFO / WARN / ERROR）
         * @param component  组件标识
         * @param message    脱敏日志正文
         * @return 校验通过的运行日志条目
         */
        public static DeviceRuntimeLogEntry of(
                long sequence,
                long uptimeMs,
                Instant occurredAt,
                String level,
                String component,
                String message) {
            if (sequence < 0) {
                throw new IllegalArgumentException("运行日志 sequence 不能为负数");
            }
            if (uptimeMs < 0) {
                throw new IllegalArgumentException("运行日志 uptimeMs 不能为负数");
            }
            return new DeviceRuntimeLogEntry(
                    Long.toString(sequence),
                    Long.toString(uptimeMs),
                    occurredAt,
                    level,
                    component,
                    message);
        }
    }

    /**
     * 设备运行日志上报批次（MQTT {@code up/log} 与 HTTP {@code /device-access/v1/runtime-logs}）。
     *
     * @param messageId 规范 UUIDv7 批次 ID
     * @param bootId    当前启动会话 UUIDv4
     * @param entries   1..8 条运行日志
     */
    public record DeviceRuntimeLogRequest(
            UUID messageId,
            UUID bootId,
            List<DeviceRuntimeLogEntry> entries) {

        /**
         * 紧凑构造器：保护性复制日志条目列表。
         */
        public DeviceRuntimeLogRequest {
            entries = entries == null ? List.of() : List.copyOf(entries);
        }
    }

    /**
     * 设备认证授时请求（MQTT {@code up/time/request}）。
     *
     * @param requestId 32 位小写十六进制随机 nonce
     */
    public record DeviceTimeRequest(String requestId) {
    }

    /**
     * 平台认证授时响应（MQTT {@code down/time/reply}）。
     *
     * @param requestId    回显的 32 位小写十六进制 nonce
     * @param serverTimeMs 平台采样 UTC 毫秒时间戳
     * @param resolutionMs 分辨率毫秒数（固定为 1）
     */
    public record DeviceTimeResponse(
            String requestId,
            long serverTimeMs,
            int resolutionMs) {
    }
}
