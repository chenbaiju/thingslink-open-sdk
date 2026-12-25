package io.thingslink.sdk.bridge.spi;

import java.util.List;
import java.util.Map;

/**
 * 存量非标设备协议编解码扩展接口（无状态纯函数式设计）。
 */
public interface ProtocolConverter {

    /**
     * 将存量硬件上行的单帧原始字节解码为一条或多条标准 ThingsLink 上行消息。
     *
     * @param rawDeviceId 底层连接器提取的设备原始硬件标识（如 IMEI / 从站地址）
     * @param deviceKey   经 {@link DeviceIdentityResolver} 映射后的平台设备协议键
     * @param rawFrame    单帧完整字节数组（已通过连接器最大帧长校验）
     * @return 标准化上行消息列表（忽略心跳帧时可返回空列表）
     */
    List<BridgeUplinkMessage> decodeUplink(String rawDeviceId, String deviceKey, byte[] rawFrame);

    /**
     * 将平台下发的下行命令编码为存量硬件可识别的原始下行字节帧（可选实现）。
     *
     * @param deviceKey  设备协议键
     * @param commandKey 命令键
     * @param input      命令入参映射
     * @return 待发往存量硬件的原始帧字节
     */
    default byte[] encodeDownlinkCommand(String deviceKey, String commandKey, Map<String, Object> input) {
        throw new UnsupportedOperationException("当前协议转换器未实现下行命令编码: " + commandKey);
    }
}
