package io.thingslink.sdk.bridge.spi;

/**
 * 存量设备南向传输连接器生命周期接口（如 TCP 监听、HTTP 厂商回调、Modbus 轮询）。
 */
public interface ProtocolConnector extends AutoCloseable {

    /**
     * 获取连接器唯一名称。
     *
     * @return 连接器名称
     */
    String name();

    /**
     * 启动南向传输监听或轮询。
     */
    void start();

    /**
     * 优雅停止南向连接器并释放端口与线程资源。
     */
    @Override
    void close();
}
