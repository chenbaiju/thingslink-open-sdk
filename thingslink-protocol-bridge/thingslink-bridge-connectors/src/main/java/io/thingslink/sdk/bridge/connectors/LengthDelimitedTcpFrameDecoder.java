package io.thingslink.sdk.bridge.connectors;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Objects;

/**
 * 私有 TCP 设备防 OOM 长度前缀帧解码器（严格执行默认 64 KiB 单帧上限）。
 *
 * <p>帧格式：2 字节大端无符号长度头 + 载荷字节，超限立即拒绝并要求关闭异常连接。
 */
public final class LengthDelimitedTcpFrameDecoder {

    /** 默认单帧最大允许字节数（64 KiB）。 */
    public static final int DEFAULT_MAX_FRAME_BYTES = 65_536;

    private final int maxFrameBytes;

    /**
     * 使用默认 64 KiB 帧上限构造解码器。
     */
    public LengthDelimitedTcpFrameDecoder() {
        this(DEFAULT_MAX_FRAME_BYTES);
    }

    /**
     * 使用指定帧上限构造解码器。
     *
     * @param maxFrameBytes 最大允许单帧字节数（1..65536）
     */
    public LengthDelimitedTcpFrameDecoder(int maxFrameBytes) {
        if (maxFrameBytes <= 0 || maxFrameBytes > DEFAULT_MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("TCP 单帧上限必须在 1..65536 字节之间");
        }
        this.maxFrameBytes = maxFrameBytes;
    }

    /**
     * 从输入流读取一帧完整数据；流正常结束返回 null，超限立即抛出 {@link FrameTooLargeException}。
     *
     * @param input TCP 连接输入流
     * @return 单帧载荷字节，到达流尾返回 null
     * @throws IOException 读取流异常时抛出
     */
    public byte[] readNextFrame(InputStream input) throws IOException {
        Objects.requireNonNull(input, "input 不能为空");
        byte[] header = input.readNBytes(2);
        if (header.length == 0) {
            return null;
        }
        if (header.length < 2) {
            throw new IOException("TCP 长度头不完整，连接已提前关闭");
        }
        int length = Short.toUnsignedInt(ByteBuffer.wrap(header).getShort());
        if (length == 0) {
            throw new IOException("拒绝长度为 0 的空帧");
        }
        if (length > maxFrameBytes) {
            throw new FrameTooLargeException("TCP 帧长度 " + length + " 字节超过安全上限 " + maxFrameBytes + " 字节");
        }
        byte[] body = input.readNBytes(length);
        if (body.length < length) {
            throw new IOException("TCP 帧正文截断，期望 " + length + " 字节，实际 " + body.length + " 字节");
        }
        return body;
    }

    /**
     * 将单帧载荷编码为 2 字节大端长度前缀帧（便于集成测试与模拟器使用）。
     *
     * @param payload 原始帧载荷
     * @return 带 2 字节长度头的完整帧字节
     */
    public byte[] encodeFrame(byte[] payload) {
        Objects.requireNonNull(payload, "payload 不能为空");
        if (payload.length == 0 || payload.length > maxFrameBytes) {
            throw new IllegalArgumentException("帧载荷长度超出允许范围 1.." + maxFrameBytes);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(payload.length + 2);
        out.write((payload.length >>> 8) & 0xFF);
        out.write(payload.length & 0xFF);
        out.writeBytes(payload);
        return out.toByteArray();
    }

    /**
     * 超过最大允许帧长时抛出的安全保护异常。
     */
    public static final class FrameTooLargeException extends IOException {
        /**
         * 构造超长帧异常。
         *
         * @param message 错误说明
         */
        public FrameTooLargeException(String message) {
            super(message);
        }
    }
}
