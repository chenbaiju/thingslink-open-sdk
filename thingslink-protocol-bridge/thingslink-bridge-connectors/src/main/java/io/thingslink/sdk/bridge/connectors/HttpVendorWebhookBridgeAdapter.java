package io.thingslink.sdk.bridge.connectors;

import io.thingslink.sdk.bridge.core.MqttSessionPoolBridge;

import java.util.Objects;

/**
 * 第三方厂商 HTTP 回调转南向设备接入适配器。
 *
 * <p>遵循 ThingsLink 架构边界：不经北向开放 API 伪造设备遥测，而是将第三方厂商平台推送的设备报文
 * 经由本适配器转交 {@link MqttSessionPoolBridge}，持真实设备 MQTT 凭据从南向合规上行。
 */
public final class HttpVendorWebhookBridgeAdapter {

    /** 单次第三方回调正文最大允许字节数（64 KiB）。 */
    public static final int MAX_CALLBACK_BYTES = 65_536;

    private final MqttSessionPoolBridge bridge;

    /**
     * 构造第三方 HTTP 回调桥接适配器。
     *
     * @param bridge 北向 MQTT 会话池桥接内核
     */
    public HttpVendorWebhookBridgeAdapter(MqttSessionPoolBridge bridge) {
        this.bridge = Objects.requireNonNull(bridge, "bridge 不能为空");
    }

    /**
     * 接收单条第三方厂商 HTTP 回调并转发至设备南向通道。
     *
     * @param vendorDeviceId 第三方厂商侧设备标识
     * @param rawBody        回调原始 UTF-8 正文字节
     * @return 转发统计结果
     */
    public MqttSessionPoolBridge.ForwardResult acceptCallback(String vendorDeviceId, byte[] rawBody) {
        if (vendorDeviceId == null || vendorDeviceId.isBlank()) {
            throw new IllegalArgumentException("vendorDeviceId 不能为空");
        }
        if (rawBody == null || rawBody.length == 0 || rawBody.length > MAX_CALLBACK_BYTES) {
            throw new IllegalArgumentException("回调正文大小必须在 1..65536 字节之间");
        }
        return bridge.handleSouthboundFrame(vendorDeviceId.trim(), rawBody);
    }
}
