package io.thingslink.sdk.openapi.json;

import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * ThingsLink 开放 SDK 高精度 JSON 编解码工具。
 *
 * <p>严格对齐平台数值精度策略：浮点数统一反序列化为 {@code BigDecimal}，整数统一保留精确数值且不裁剪尾随零，
 * 同时忽略服务端后续前向演进新增的可选字段，确保客户端向前兼容。
 */
public final class ThingsLinkJson {

    private static final ObjectMapper SHARED_MAPPER = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .enable(DeserializationFeature.USE_BIG_INTEGER_FOR_INTS)
            .enable(JsonNodeFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private ThingsLinkJson() {
    }

    /**
     * 获取线程安全的共享高精度 {@link ObjectMapper} 实例。
     *
     * @return 不可变配置的高精度 JSON 映射器
     */
    public static ObjectMapper mapper() {
        return SHARED_MAPPER;
    }

    /**
     * 将对象序列化为 UTF-8 JSON 字符串。
     *
     * @param value 待序列化对象
     * @return JSON 字符串
     */
    public static String toJson(Object value) {
        return SHARED_MAPPER.writeValueAsString(value);
    }

    /**
     * 将对象序列化为 UTF-8 JSON 字节数组。
     *
     * @param value 待序列化对象
     * @return UTF-8 字节数组
     */
    public static byte[] toJsonBytes(Object value) {
        return SHARED_MAPPER.writeValueAsBytes(value);
    }

    /**
     * 将 JSON 文本解析为不可变树节点。
     *
     * @param json JSON 文本
     * @return JSON 节点
     */
    public static JsonNode readTree(String json) {
        return SHARED_MAPPER.readTree(json);
    }

    /**
     * 将 UTF-8 JSON 字节解析为不可变树节点。
     *
     * @param bytes UTF-8 JSON 字节
     * @return JSON 节点
     */
    public static JsonNode readTree(byte[] bytes) {
        return SHARED_MAPPER.readTree(bytes);
    }

    /**
     * 将 JSON 文本反序列化为目标类型。
     *
     * @param json JSON 文本
     * @param type 目标类
     * @param <T>  目标泛型
     * @return 反序列化结果
     */
    public static <T> T fromJson(String json, Class<T> type) {
        return SHARED_MAPPER.readValue(json, type);
    }

    /**
     * 将 UTF-8 JSON 字节反序列化为目标类型。
     *
     * @param bytes UTF-8 JSON 字节
     * @param type  目标类
     * @param <T>   目标泛型
     * @return 反序列化结果
     */
    public static <T> T fromJsonBytes(byte[] bytes, Class<T> type) {
        return SHARED_MAPPER.readValue(bytes, type);
    }
}
