package io.thingslink.sdk.core.webhook;

import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import tools.jackson.databind.JsonNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * ThingsLink 公开 Webhook 5 头 HMAC-SHA256 严格验签与信封解析器。
 *
 * <p>严格对齐平台 {@code PublicWebhookSender} 与 {@code WebhookSignatures}：
 * <ul>
 *     <li>必需且唯一的 5 个请求头：{@code X-ThingsLink-Delivery-Id}、{@code X-ThingsLink-Timestamp}、
 *     {@code X-ThingsLink-Nonce}、{@code X-ThingsLink-Signature}、{@code X-ThingsLink-Key-Id}，任一重复即拒绝；</li>
 *     <li>签名原文：{@code timestamp + "\n" + nonce + "\n" + deliveryId + "\n" + rawBodyBytes}，
 *     结果格式为 {@code v1=} + 64 位小写 Hex HMAC-SHA256，使用常量时间比对；</li>
 *     <li>严格限制正文 {@code <= 262,144} 字节（256 KiB）、时间戳窗口默认 {@code ±300s}、
 *     校验顶层 JSON {@code deliveryId} 与请求头完全一致；</li>
 *     <li>支持 {@code current} + {@code previous} 双密钥轮换，关闭时自动将内存密钥字节清零。</li>
 * </ul>
 */
public final class WebhookSignatureVerifier implements AutoCloseable {

    /** 投递唯一标识请求头。 */
    public static final String HEADER_DELIVERY_ID = "X-ThingsLink-Delivery-Id";
    /** 秒级 Unix 时间戳请求头。 */
    public static final String HEADER_TIMESTAMP = "X-ThingsLink-Timestamp";
    /** 防重放随机串请求头。 */
    public static final String HEADER_NONCE = "X-ThingsLink-Nonce";
    /** HMAC-SHA256 签名请求头（{@code v1=<hex>}）。 */
    public static final String HEADER_SIGNATURE = "X-ThingsLink-Signature";
    /** 签名密钥标识请求头。 */
    public static final String HEADER_KEY_ID = "X-ThingsLink-Key-Id";

    /** 公开 Webhook 原始正文最大允许字节数（256 KiB）。 */
    public static final int MAX_BODY_BYTES = 262_144;
    /** 默认防重放时间容差窗口（秒）。 */
    public static final long DEFAULT_TOLERANCE_SECONDS = 300L;

    private final Map<String, byte[]> keysById;
    private final long toleranceSeconds;
    private final Clock clock;
    private volatile boolean closed;

    private WebhookSignatureVerifier(Map<String, byte[]> keysById, long toleranceSeconds, Clock clock) {
        if (keysById == null || keysById.isEmpty()) {
            throw new IllegalArgumentException("至少必须配置一把 Webhook 验签密钥");
        }
        this.keysById = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : keysById.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null || entry.getValue().length == 0) {
                throw new IllegalArgumentException("Webhook 密钥 ID 与密钥字节不能为空");
            }
            this.keysById.put(entry.getKey().trim(), Arrays.copyOf(entry.getValue(), entry.getValue().length));
        }
        if (toleranceSeconds <= 0) {
            throw new IllegalArgumentException("时间戳防重放窗口必须大于零");
        }
        this.toleranceSeconds = toleranceSeconds;
        this.clock = Objects.requireNonNull(clock, "时钟不能为空");
    }

    /**
     * 使用当前密钥及可选上一代轮换密钥构造验签器（支持 Base64 或原始字节）。
     *
     * @param currentKeyId   当前密钥 ID
     * @param currentSecret  当前密钥字节数组（内部会安全拷贝）
     * @param previousKeyId  上一代密钥 ID（可选）
     * @param previousSecret 上一代密钥字节数组（可选）
     * @return 验签器实例
     */
    public static WebhookSignatureVerifier ofKeys(
            String currentKeyId,
            byte[] currentSecret,
            String previousKeyId,
            byte[] previousSecret) {
        return ofKeys(currentKeyId, currentSecret, previousKeyId, previousSecret, DEFAULT_TOLERANCE_SECONDS, Clock.systemUTC());
    }

    /**
     * 使用自定义时钟与防重放窗口构造验签器（便于单元测试注入确定性时钟）。
     *
     * @param currentKeyId     当前密钥 ID
     * @param currentSecret    当前密钥字节
     * @param previousKeyId    上一代密钥 ID（可空）
     * @param previousSecret   上一代密钥字节（可空）
     * @param toleranceSeconds 允许的时间偏差秒数
     * @param clock            时钟源
     * @return 验签器实例
     */
    public static WebhookSignatureVerifier ofKeys(
            String currentKeyId,
            byte[] currentSecret,
            String previousKeyId,
            byte[] previousSecret,
            long toleranceSeconds,
            Clock clock) {
        Map<String, byte[]> map = new HashMap<>();
        map.put(currentKeyId, currentSecret);
        if (previousKeyId != null && !previousKeyId.isBlank() && previousSecret != null && previousSecret.length > 0) {
            map.put(previousKeyId, previousSecret);
        }
        return new WebhookSignatureVerifier(map, toleranceSeconds, clock);
    }

    /**
     * 从 Base64 编码密钥构造双密钥轮换验签器。
     *
     * @param currentKeyId         当前密钥 ID
     * @param currentSecretBase64  当前 Base64 密钥
     * @param previousKeyId        上一代密钥 ID（可空）
     * @param previousSecretBase64 上一代 Base64 密钥（可空）
     * @return 验签器实例
     */
    public static WebhookSignatureVerifier ofBase64Keys(
            String currentKeyId,
            String currentSecretBase64,
            String previousKeyId,
            String previousSecretBase64) {
        byte[] current = Base64.getDecoder().decode(Objects.requireNonNull(currentSecretBase64, "currentSecretBase64 不能为空").trim());
        byte[] previous = (previousSecretBase64 != null && !previousSecretBase64.isBlank())
                ? Base64.getDecoder().decode(previousSecretBase64.trim())
                : null;
        try {
            return ofKeys(currentKeyId, current, previousKeyId, previous);
        } finally {
            Arrays.fill(current, (byte) 0);
            if (previous != null) {
                Arrays.fill(previous, (byte) 0);
            }
        }
    }

    /**
     * 使用平台同源算法计算 {@code v1=} HMAC-SHA256 签名（便于生成测试向量与本地联调）。
     *
     * @param secret     签名密钥字节
     * @param timestamp  秒级时间戳
     * @param nonce      随机防重放串
     * @param deliveryId 投递 UUID
     * @param rawBody    原始 UTF-8 正文字节
     * @return {@code v1=<64位小写hex>} 签名文本
     */
    public static String sign(byte[] secret, long timestamp, String nonce, UUID deliveryId, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update((timestamp + "\n" + nonce + "\n" + deliveryId + "\n").getBytes(StandardCharsets.UTF_8));
            return "v1=" + HexFormat.of().formatHex(mac.doFinal(rawBody));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 算法不可用", impossible);
        }
    }

    /**
     * 校验多值 HTTP 请求头与原始正文字节，验证通过后返回完整解析信封与正文 SHA-256 摘要。
     *
     * @param headers 大小写无关的 HTTP 请求头多值映射
     * @param rawBody 原始未改写请求体字节
     * @return 验证结果
     */
    public VerificationResult verify(Map<String, List<String>> headers, byte[] rawBody) {
        if (closed) {
            throw new IllegalStateException("WebhookSignatureVerifier 已关闭且密钥已擦除");
        }
        if (rawBody == null || rawBody.length == 0) {
            return VerificationResult.rejected(RejectReason.MALFORMED_BODY, "Webhook 请求体不能为空");
        }
        if (rawBody.length > MAX_BODY_BYTES) {
            return VerificationResult.rejected(RejectReason.BODY_TOO_LARGE, "Webhook 请求体超过 256 KiB 上限");
        }

        HeaderExtraction deliveryHeader = extractSingleHeader(headers, HEADER_DELIVERY_ID);
        if (deliveryHeader.error != null) {
            return VerificationResult.rejected(deliveryHeader.error, deliveryHeader.message);
        }
        HeaderExtraction timestampHeader = extractSingleHeader(headers, HEADER_TIMESTAMP);
        if (timestampHeader.error != null) {
            return VerificationResult.rejected(timestampHeader.error, timestampHeader.message);
        }
        HeaderExtraction nonceHeader = extractSingleHeader(headers, HEADER_NONCE);
        if (nonceHeader.error != null) {
            return VerificationResult.rejected(nonceHeader.error, nonceHeader.message);
        }
        HeaderExtraction signatureHeader = extractSingleHeader(headers, HEADER_SIGNATURE);
        if (signatureHeader.error != null) {
            return VerificationResult.rejected(signatureHeader.error, signatureHeader.message);
        }
        HeaderExtraction keyIdHeader = extractSingleHeader(headers, HEADER_KEY_ID);
        if (keyIdHeader.error != null) {
            return VerificationResult.rejected(keyIdHeader.error, keyIdHeader.message);
        }

        UUID deliveryId;
        try {
            deliveryId = UUID.fromString(deliveryHeader.value);
        } catch (IllegalArgumentException invalidUuid) {
            return VerificationResult.rejected(RejectReason.INVALID_HEADER, "X-ThingsLink-Delivery-Id 不是合法 UUID");
        }

        long timestamp;
        try {
            timestamp = Long.parseLong(timestampHeader.value);
        } catch (NumberFormatException invalidTs) {
            return VerificationResult.rejected(RejectReason.INVALID_HEADER, "X-ThingsLink-Timestamp 不是合法秒级时间戳");
        }

        long nowSeconds = clock.instant().getEpochSecond();
        if (Math.abs(nowSeconds - timestamp) > toleranceSeconds) {
            return VerificationResult.rejected(RejectReason.TIMESTAMP_OUT_OF_WINDOW, "Webhook 时间戳超出防重放窗口");
        }

        byte[] secret = keysById.get(keyIdHeader.value);
        if (secret == null) {
            return VerificationResult.rejected(RejectReason.UNKNOWN_KEY_ID, "未知的 Webhook 签名密钥 ID");
        }

        String expectedSignature = sign(secret, timestamp, nonceHeader.value, deliveryId, rawBody);
        boolean matched = MessageDigest.isEqual(
                expectedSignature.getBytes(StandardCharsets.UTF_8),
                signatureHeader.value.getBytes(StandardCharsets.UTF_8));
        if (!matched) {
            return VerificationResult.rejected(RejectReason.SIGNATURE_MISMATCH, "Webhook HMAC-SHA256 签名校验失败");
        }

        JsonNode root;
        try {
            root = ThingsLinkJson.readTree(rawBody);
        } catch (RuntimeException invalidJson) {
            return VerificationResult.rejected(RejectReason.MALFORMED_BODY, "Webhook JSON 正文解析失败");
        }

        if (root == null || !root.isObject() || !root.path("deliveryId").isString() || !root.path("event").isObject()) {
            return VerificationResult.rejected(RejectReason.MALFORMED_BODY, "Webhook 信封缺少顶层 deliveryId 或 event 对象");
        }
        if (!deliveryId.toString().equals(root.path("deliveryId").asString())) {
            return VerificationResult.rejected(RejectReason.DELIVERY_ID_MISMATCH, "请求头 deliveryId 与正文顶层 deliveryId 不一致");
        }

        JsonNode eventNode = root.path("event");
        if (!eventNode.path("eventId").isString() || !eventNode.path("eventType").isString()) {
            return VerificationResult.rejected(RejectReason.MALFORMED_BODY, "Webhook event 对象缺少 eventId 或 eventType");
        }
        UUID eventId;
        try {
            eventId = UUID.fromString(eventNode.path("eventId").asString());
        } catch (IllegalArgumentException invalidEventId) {
            return VerificationResult.rejected(RejectReason.MALFORMED_BODY, "Webhook eventId 不是合法 UUID");
        }

        UUID deviceId = eventNode.hasNonNull("deviceId") && eventNode.path("deviceId").isString()
                ? UUID.fromString(eventNode.path("deviceId").asString()) : null;
        Instant occurredAt = parseOptionalInstant(eventNode.path("occurredAt"));
        Instant recordedAt = parseOptionalInstant(eventNode.path("recordedAt"));
        String bodySha256 = sha256Hex(rawBody);

        VerifiedWebhookDelivery delivery = new VerifiedWebhookDelivery(
                deliveryId,
                eventId,
                eventNode.path("eventType").asString(),
                eventNode.path("schemaVersion").asInt(1),
                deviceId,
                keyIdHeader.value,
                nonceHeader.value,
                timestamp,
                occurredAt,
                recordedAt,
                eventNode.path("traceId").asString(null),
                bodySha256,
                eventNode.path("payload"));
        return VerificationResult.verified(delivery);
    }

    /**
     * 将已验签的公开 Webhook 投递转换为统一的 {@link ThingsLinkInboundEvent}（覆盖支持的设备事件类型）。
     *
     * @param delivery 已验签的 Webhook 投递对象
     * @return 对应的统一入站事件（如为非设备类扩展事件则返回空）
     */
    public static Optional<ThingsLinkInboundEvent> toInboundEvent(VerifiedWebhookDelivery delivery) {
        Objects.requireNonNull(delivery, "delivery 不能为空");
        Instant ts = delivery.recordedAt() != null ? delivery.recordedAt()
                : (delivery.occurredAt() != null ? delivery.occurredAt() : Instant.ofEpochSecond(delivery.timestamp()));
        JsonNode payload = delivery.payload();
        return switch (delivery.eventType()) {
            case "device.property.report" -> {
                Map<String, JsonNode> props = new LinkedHashMap<>();
                JsonNode propertiesNode = payload.path("properties");
                if (propertiesNode.isObject()) {
                    propertiesNode.properties().forEach(entry -> {
                        JsonNode valueJson = entry.getValue().path("valueJson");
                        if (valueJson.isString()) {
                            props.put(entry.getKey(), ThingsLinkJson.readTree(valueJson.asString()));
                        } else {
                            props.put(entry.getKey(), entry.getValue());
                        }
                    });
                }
                yield Optional.of(new ThingsLinkInboundEvent.PropertyReportMessage(
                        ThingsLinkInboundEvent.EventChannel.WEBHOOK, delivery.deviceId(), null, ts, props));
            }
            case "device.online", "device.offline" -> {
                boolean online = "device.online".equals(delivery.eventType());
                yield Optional.of(new ThingsLinkInboundEvent.DevicePresenceMessage(
                        ThingsLinkInboundEvent.EventChannel.WEBHOOK, delivery.deviceId(), null, ts,
                        online, online ? "online" : "offline"));
            }
            case "alarm.triggered", "alarm.recovered" -> {
                boolean active = "alarm.triggered".equals(delivery.eventType());
                Integer level = active ? switch (payload.path("severity").asString("")) {
                    case "CRITICAL" -> 3;
                    case "MAJOR" -> 2;
                    case "MINOR", "WARNING", "INFO" -> 1;
                    default -> null;
                } : null;
                yield Optional.of(new ThingsLinkInboundEvent.AlarmEventMessage(
                        ThingsLinkInboundEvent.EventChannel.WEBHOOK,
                        delivery.deviceId(),
                        null,
                        ts,
                        payload.path("ruleId").asString(null),
                        payload.hasNonNull("ruleName") ? payload.path("ruleName").asString() : null,
                        active,
                        level,
                        delivery.occurredAt() != null ? delivery.occurredAt() : ts));
            }
            case "command.completed" -> Optional.of(new ThingsLinkInboundEvent.CommandReplyMessage(
                    ThingsLinkInboundEvent.EventChannel.WEBHOOK,
                    delivery.deviceId(),
                    null,
                    ts,
                    payload.path("commandKey").asString(null),
                    payload.path("commandId").asString(null),
                    payload.path("status").asString(null),
                    resolveCommandReplyOutput(payload)));
            default -> Optional.empty();
        };
    }

    /**
     * 解析命令完成事件输出载荷：优先解析服务端 {@code responseJson}（JSON 文本或节点），缺失时向后兼容回退 {@code output}。
     */
    private static JsonNode resolveCommandReplyOutput(JsonNode payload) {
        JsonNode responseJson = payload.path("responseJson");
        if (responseJson.isString()) {
            String text = responseJson.asString();
            if (!text.isBlank()) {
                try {
                    return ThingsLinkJson.readTree(text);
                } catch (RuntimeException ignored) {
                    // 非法 JSON 文本时保留原始文本节点，避免中断入站消费
                    return responseJson;
                }
            }
        } else if (!responseJson.isMissingNode() && !responseJson.isNull()) {
            return responseJson;
        }
        return payload.path("output");
    }

    /**
     * 关闭验签器并将内存中的所有密钥字节覆写清零。
     */
    @Override
    public void close() {
        closed = true;
        for (byte[] secret : keysById.values()) {
            Arrays.fill(secret, (byte) 0);
        }
        keysById.clear();
    }

    private static HeaderExtraction extractSingleHeader(Map<String, List<String>> headers, String targetName) {
        if (headers == null) {
            return new HeaderExtraction(null, RejectReason.MISSING_HEADER, "缺少必需请求头: " + targetName);
        }
        List<String> matched = null;
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(targetName)) {
                if (matched != null) {
                    return new HeaderExtraction(null, RejectReason.DUPLICATE_HEADER, "请求头重复: " + targetName);
                }
                matched = entry.getValue();
            }
        }
        if (matched == null || matched.isEmpty()) {
            return new HeaderExtraction(null, RejectReason.MISSING_HEADER, "缺少必需请求头: " + targetName);
        }
        if (matched.size() != 1) {
            return new HeaderExtraction(null, RejectReason.DUPLICATE_HEADER, "请求头只能出现一次: " + targetName);
        }
        String value = matched.getFirst();
        if (value == null || value.isBlank()) {
            return new HeaderExtraction(null, RejectReason.MISSING_HEADER, "请求头不能为空: " + targetName);
        }
        return new HeaderExtraction(value.trim(), null, null);
    }

    private static Instant parseOptionalInstant(JsonNode node) {
        if (node == null || !node.isString()) {
            return null;
        }
        try {
            return Instant.parse(node.asString());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (GeneralSecurityException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    private record HeaderExtraction(String value, RejectReason error, String message) {
    }

    /**
     * Webhook 验签拒绝原因枚举。
     */
    public enum RejectReason {
        /** 缺少必需请求头。 */
        MISSING_HEADER,
        /** 必需请求头出现多份副本。 */
        DUPLICATE_HEADER,
        /** 请求头格式非法。 */
        INVALID_HEADER,
        /** 正文超过 256 KiB 限制。 */
        BODY_TOO_LARGE,
        /** 时间戳超出允许偏差窗口。 */
        TIMESTAMP_OUT_OF_WINDOW,
        /** 未找到匹配的签名密钥 ID。 */
        UNKNOWN_KEY_ID,
        /** HMAC-SHA256 签名不匹配。 */
        SIGNATURE_MISMATCH,
        /** 正文 JSON 结构不合法。 */
        MALFORMED_BODY,
        /** 请求头 deliveryId 与正文顶层 deliveryId 不一致。 */
        DELIVERY_ID_MISMATCH
    }

    /**
     * 验签通过后的 Webhook 投递事实。
     *
     * @param deliveryId    本次投递 ID
     * @param eventId       全局唯一事件 ID（用于业务幂等去重）
     * @param eventType     事件类型（如 {@code device.property.report}）
     * @param schemaVersion 信封模式版本
     * @param deviceId      关联设备 ID（可空）
     * @param keyId         验证通过所用的密钥 ID
     * @param nonce         防重放随机串
     * @param timestamp     请求头秒级时间戳
     * @param occurredAt    业务发生时刻（可空）
     * @param recordedAt    平台记录时刻（可空）
     * @param traceId       平台链路 ID（可空）
     * @param payloadSha256 原始请求体 SHA-256 摘要（用于检测同 eventId 篡改重放）
     * @param payload       事件业务载荷 JSON 对象节点
     */
    public record VerifiedWebhookDelivery(
            UUID deliveryId,
            UUID eventId,
            String eventType,
            int schemaVersion,
            UUID deviceId,
            String keyId,
            String nonce,
            long timestamp,
            Instant occurredAt,
            Instant recordedAt,
            String traceId,
            String payloadSha256,
            JsonNode payload) {
    }

    /**
     * Webhook 验签结果包装。
     *
     * @param valid        是否验签通过
     * @param rejectReason 拒绝原因（通过时为 null）
     * @param errorMessage 拒绝说明（通过时为 null）
     * @param delivery     验证通过的投递对象（失败时为 null）
     */
    public record VerificationResult(
            boolean valid,
            RejectReason rejectReason,
            String errorMessage,
            VerifiedWebhookDelivery delivery) {

        private static VerificationResult verified(VerifiedWebhookDelivery delivery) {
            return new VerificationResult(true, null, null, delivery);
        }

        private static VerificationResult rejected(RejectReason reason, String message) {
            return new VerificationResult(false, reason, message, null);
        }
    }
}
