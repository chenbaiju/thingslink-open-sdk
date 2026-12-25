package io.thingslink.sdk.core.exception;

/**
 * ThingsLink Open SDK 统一非受检异常基类。
 */
public class ThingsLinkException extends RuntimeException {

    /**
     * 构造带错误说明的异常。
     *
     * @param message 错误说明
     */
    public ThingsLinkException(String message) {
        super(message);
    }

    /**
     * 构造带错误说明与根因的异常。
     *
     * @param message 错误说明
     * @param cause   根因异常
     */
    public ThingsLinkException(String message, Throwable cause) {
        super(message, cause);
    }
}
