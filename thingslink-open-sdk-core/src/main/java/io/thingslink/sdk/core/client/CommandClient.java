package io.thingslink.sdk.core.client;

import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.core.exception.ThingsLinkException;
import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.error.ThingsLinkErrorCodes;
import io.thingslink.sdk.openapi.util.UuidV7Generator;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 公开 API 设备下行命令与期望属性设置客户端（需 {@code device:control} Scope）。
 */
public final class CommandClient {

    private final ThingsLinkHttpTransport transport;

    /**
     * 构造命令客户端。
     *
     * @param transport 受控 HTTP 传输器
     */
    public CommandClient(ThingsLinkHttpTransport transport) {
        this.transport = Objects.requireNonNull(transport, "传输器不能为空");
    }

    /**
     * 向设备提交下行命令（返回 202 仅表示平台受理，不代表设备已执行完毕）。
     *
     * @param deviceId       目标设备 ID
     * @param idempotencyKey 必填业务幂等键（同一业务动作重试必须复用原键）
     * @param commandKey     物模型命令键
     * @param input          命令输入参数对象
     * @return 平台受理结果
     */
    public OpenCommandDtos.CommandResult submit(
            UUID deviceId,
            String idempotencyKey,
            String commandKey,
            Map<String, Object> input) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("下发命令必须提供非空 Idempotency-Key");
        }
        UuidV7Generator.requireMemberKey(commandKey, "commandKey");
        return transport.postWrite(
                "/api/open/v1/devices/" + deviceId + "/commands",
                idempotencyKey,
                new OpenCommandDtos.CommandSubmitRequest(commandKey, input),
                OpenCommandDtos.CommandResult.class);
    }

    /**
     * 按命令 ID 查询命令当前执行状态（{@code GET /api/open/v1/devices/{deviceId}/commands/{commandId}}）。
     *
     * @param deviceId  设备 ID
     * @param commandId 命令 ID
     * @return 命令状态结果
     */
    public OpenCommandDtos.CommandResult get(UUID deviceId, UUID commandId) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        Objects.requireNonNull(commandId, "commandId 不能为空");
        return transport.get(
                "/api/open/v1/devices/" + deviceId + "/commands/" + commandId,
                null,
                OpenCommandDtos.CommandResult.class);
    }

    /**
     * 按原业务幂等键恢复查询命令受理事实（{@code GET /api/open/v1/devices/{deviceId}/commands/by-key}）。
     *
     * @param deviceId       设备 ID
     * @param idempotencyKey 原提交时使用的幂等键
     * @return 命令受理与执行结果
     */
    public OpenCommandDtos.CommandResult getByIdempotencyKey(UUID deviceId, String idempotencyKey) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey 不能为空");
        }
        return transport.get(
                "/api/open/v1/devices/" + deviceId + "/commands/by-key",
                Map.of("idempotencyKey", idempotencyKey.trim()),
                OpenCommandDtos.CommandResult.class);
    }

    /**
     * 幂等提交命令并在不确定结果（{@code 10010} 处理中、{@code 10014} 墓碑或网络超时）时自动经
     * {@code /commands/by-key} 核对平台受理事实。
     *
     * <p>遇 {@code 10009}（同键改参冲突）或配额/权限拒绝时直接上抛，绝不掩盖或自动重发。
     *
     * @param deviceId       目标设备 ID
     * @param idempotencyKey 业务幂等键
     * @param commandKey     命令键
     * @param input          命令入参
     * @return 确认后的命令受理结果
     */
    public OpenCommandDtos.CommandResult submitAndRecover(
            UUID deviceId,
            String idempotencyKey,
            String commandKey,
            Map<String, Object> input) {
        try {
            return submit(deviceId, idempotencyKey, commandKey, input);
        } catch (ThingsLinkApiException apiError) {
            int code = apiError.errorCode();
            if (code == ThingsLinkErrorCodes.IDEMPOTENCY_IN_PROGRESS
                    || code == ThingsLinkErrorCodes.IDEMPOTENCY_TOMBSTONE) {
                return getByIdempotencyKey(deviceId, idempotencyKey);
            }
            throw apiError;
        } catch (ThingsLinkException transportFailure) {
            // 网络超时等未知结果先查询原幂等键是否已被平台受理；若确实未受理（404）再抛出原始传输异常
            try {
                return getByIdempotencyKey(deviceId, idempotencyKey);
            } catch (ThingsLinkApiException recoveryError) {
                if (recoveryError.httpStatus() == 404
                        || recoveryError.errorCode() == ThingsLinkErrorCodes.RESOURCE_NOT_FOUND) {
                    throw transportFailure;
                }
                throw recoveryError;
            }
        }
    }

    /**
     * 向设备下发平台期望属性（{@code POST /api/open/v1/devices/{deviceId}/properties/set}）。
     *
     * @param deviceId       目标设备 ID
     * @param idempotencyKey 必填幂等键
     * @param properties     1..50 个期望属性键值对
     * @return 平台同事务受理回执
     */
    public OpenCommandDtos.PropertySetAccepted setProperties(
            UUID deviceId,
            String idempotencyKey,
            Map<String, Object> properties) {
        return setProperties(deviceId, idempotencyKey, null, properties);
    }

    /**
     * 向设备下发平台期望属性并支持可选物模型版本 CAS 校验（{@code POST /api/open/v1/devices/{deviceId}/properties/set}）。
     *
     * @param deviceId               目标设备 ID
     * @param idempotencyKey         必填幂等键
     * @param expectedModelVersionId 可选预期当前绑定物模型版本 ID（传入则严格 CAS）
     * @param properties             1..50 个期望属性键值对
     * @return 平台同事务受理回执
     */
    public OpenCommandDtos.PropertySetAccepted setProperties(
            UUID deviceId,
            String idempotencyKey,
            UUID expectedModelVersionId,
            Map<String, Object> properties) {
        Objects.requireNonNull(deviceId, "deviceId 不能为空");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("下发期望属性必须提供非空 Idempotency-Key");
        }
        if (properties == null || properties.isEmpty() || properties.size() > 50) {
            throw new IllegalArgumentException("期望属性集合数量必须在 1..50 之间");
        }
        return transport.postWrite(
                "/api/open/v1/devices/" + deviceId + "/properties/set",
                idempotencyKey,
                new OpenCommandDtos.PropertySetRequest(expectedModelVersionId, properties),
                OpenCommandDtos.PropertySetAccepted.class);
    }
}
