package io.thingslink.sdk.core.client;

import io.thingslink.sdk.core.http.ThingsLinkHttpTransport;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.openapi.model.ThingModelDtos;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 公开 API 设备类型与物模型编排客户端（依赖 {@code model:read} / {@code model:write} / {@code credential:read}）。
 */
public final class ModelClient {

    private final ThingsLinkHttpTransport transport;

    /**
     * 构造物模型客户端。
     *
     * @param transport 受控 HTTP 传输器
     */
    public ModelClient(ThingsLinkHttpTransport transport) {
        this.transport = Objects.requireNonNull(transport, "传输器不能为空");
    }

    /**
     * 游标分页查询项目下的设备类型列表（{@code GET /api/open/v1/device-types}）。
     *
     * @param cursor 可选下一页游标
     * @param limit  分页条数（可空）
     * @return 设备类型分页结果
     */
    public ThingModelDtos.DeviceTypePage listDeviceTypes(String cursor, Integer limit) {
        Map<String, String> params = new LinkedHashMap<>();
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        if (limit != null) {
            params.put("limit", Integer.toString(limit));
        }
        return transport.get("/api/open/v1/device-types", params, ThingModelDtos.DeviceTypePage.class);
    }

    /**
     * 按 {@code typeKey} 在项目中查找既有设备类型。
     *
     * @param typeKey 设备类型唯一键
     * @return 匹配的设备类型摘要
     */
    public Optional<ThingModelDtos.DeviceTypeSummary> findByTypeKey(String typeKey) {
        Objects.requireNonNull(typeKey, "typeKey 不能为空");
        String cursor = null;
        do {
            ThingModelDtos.DeviceTypePage page = listDeviceTypes(cursor, 50);
            for (ThingModelDtos.DeviceTypeSummary item : page.items()) {
                if (typeKey.equals(item.typeKey())) {
                    return Optional.of(item);
                }
            }
            cursor = (page.hasMore() && page.nextCursor() != null && !page.nextCursor().isBlank())
                    ? page.nextCursor() : null;
        } while (cursor != null);
        return Optional.empty();
    }

    /**
     * 查询单个设备类型详情（{@code GET /api/open/v1/device-types/{typeId}}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @return 设备类型详情
     */
    public ThingModelDtos.DeviceTypeSummary getDeviceType(UUID deviceTypeId) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        return transport.get("/api/open/v1/device-types/" + deviceTypeId, null, ThingModelDtos.DeviceTypeSummary.class);
    }

    /**
     * 创建新的草稿态设备类型（{@code POST /api/open/v1/device-types}）。
     *
     * @param idempotencyKey 可选幂等键
     * @param request        创建请求
     * @return 新建设备类型摘要
     */
    public ThingModelDtos.DeviceTypeSummary createDeviceType(
            String idempotencyKey,
            ThingModelDtos.CreateDeviceTypeRequest request) {
        Objects.requireNonNull(request, "创建请求不能为空");
        return transport.postWrite("/api/open/v1/device-types", idempotencyKey, request, ThingModelDtos.DeviceTypeSummary.class);
    }

    /**
     * 查询设备类型属性定义列表（{@code GET /api/open/v1/device-types/{typeId}/properties}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @return 不可变属性定义列表
     */
    public List<ThingModelDtos.PropertyDefinitionResponse> listProperties(UUID deviceTypeId) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        ThingModelDtos.PropertyDefinitionResponse[] items = transport.get(
                "/api/open/v1/device-types/" + deviceTypeId + "/properties",
                null,
                ThingModelDtos.PropertyDefinitionResponse[].class);
        return items == null ? List.of() : List.of(items);
    }

    /**
     * 为草稿态设备类型新增属性定义（{@code POST /api/open/v1/device-types/{typeId}/properties}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @param request      属性定义请求
     * @return 创建后的属性定义投影
     */
    public ThingModelDtos.PropertyDefinitionResponse addProperty(
            UUID deviceTypeId,
            ThingModelDtos.PropertyDefinitionRequest request) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        Objects.requireNonNull(request, "属性定义不能为空");
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/properties",
                null,
                request,
                ThingModelDtos.PropertyDefinitionResponse.class);
    }

    /**
     * 查询设备类型事件定义列表（{@code GET /api/open/v1/device-types/{typeId}/events}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @return 不可变事件定义列表
     */
    public List<ThingModelDtos.EventDefinitionResponse> listEvents(UUID deviceTypeId) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        ThingModelDtos.EventDefinitionResponse[] items = transport.get(
                "/api/open/v1/device-types/" + deviceTypeId + "/events",
                null,
                ThingModelDtos.EventDefinitionResponse[].class);
        return items == null ? List.of() : List.of(items);
    }

    /**
     * 为草稿态设备类型新增逐次独立事件定义（{@code POST /api/open/v1/device-types/{typeId}/events}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @param request      事件定义请求
     * @return 创建后的事件定义投影
     */
    public ThingModelDtos.EventDefinitionResponse addEvent(
            UUID deviceTypeId,
            ThingModelDtos.EventDefinitionRequest request) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        Objects.requireNonNull(request, "事件定义不能为空");
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/events",
                null,
                request,
                ThingModelDtos.EventDefinitionResponse.class);
    }

    /**
     * 查询设备类型命令定义列表（{@code GET /api/open/v1/device-types/{typeId}/commands}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @return 不可变命令定义列表
     */
    public List<ThingModelDtos.CommandDefinitionResponse> listCommands(UUID deviceTypeId) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        ThingModelDtos.CommandDefinitionResponse[] items = transport.get(
                "/api/open/v1/device-types/" + deviceTypeId + "/commands",
                null,
                ThingModelDtos.CommandDefinitionResponse[].class);
        return items == null ? List.of() : List.of(items);
    }

    /**
     * 为草稿态设备类型新增下行命令定义（{@code POST /api/open/v1/device-types/{typeId}/commands}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @param request      命令定义请求
     * @return 创建后的命令定义投影
     */
    public ThingModelDtos.CommandDefinitionResponse addCommand(
            UUID deviceTypeId,
            ThingModelDtos.CommandDefinitionRequest request) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        Objects.requireNonNull(request, "命令定义不能为空");
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/commands",
                null,
                request,
                ThingModelDtos.CommandDefinitionResponse.class);
    }

    /**
     * 首次发布草稿设备类型并冻结 {@code 1.0.0} 不可变物模型版本（{@code POST /api/open/v1/device-types/{typeId}/publish}）。
     *
     * @param deviceTypeId   设备类型 ID
     * @param idempotencyKey 可选幂等键
     * @return 发布后的设备类型摘要（含 {@code latestModelVersionId} 与 {@code latestModelVersionNumber}）
     */
    public ThingModelDtos.DeviceTypeSummary publishDeviceType(UUID deviceTypeId, String idempotencyKey) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/publish",
                idempotencyKey,
                null,
                ThingModelDtos.DeviceTypeSummary.class);
    }

    /**
     * 游标分页查询已发布物模型版本摘要历史（{@code GET /api/open/v1/device-types/{typeId}/thing-model-versions}）。
     *
     * @param deviceTypeId 设备类型 ID
     * @param cursor       可选分页游标
     * @param limit        可选每页条数
     * @return 物模型版本摘要分页结果
     */
    public ThingModelDtos.ThingModelVersionPage listThingModelVersions(
            UUID deviceTypeId,
            String cursor,
            Integer limit) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        Map<String, String> params = new LinkedHashMap<>();
        if (cursor != null && !cursor.isBlank()) {
            params.put("cursor", cursor);
        }
        if (limit != null) {
            params.put("limit", Integer.toString(limit));
        }
        return transport.get(
                "/api/open/v1/device-types/" + deviceTypeId + "/thing-model-versions",
                params,
                ThingModelDtos.ThingModelVersionPage.class);
    }

    /**
     * 为已发布设备类型发布完整新不可变物模型版本（{@code POST /api/open/v1/device-types/{typeId}/thing-model-versions}）。
     *
     * <p>服务端按 {@code (deviceTypeId, versionNumber)} 精确重放，不要求 {@code Idempotency-Key} 请求头。
     *
     * @param deviceTypeId 设备类型 ID
     * @param request      完整新版本发布请求（含 {@code versionNumber}、{@code changeLevel} 与三段 {@code modelSnapshot}）
     * @return 发布结果（含不可变版本身份与 {@code replayed} 标志）
     */
    public ThingModelDtos.ThingModelVersionPublishResponse publishNewVersion(
            UUID deviceTypeId,
            ThingModelDtos.PublishModelVersionRequest request) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        Objects.requireNonNull(request, "版本发布请求不能为空");
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/thing-model-versions",
                null,
                request,
                ThingModelDtos.ThingModelVersionPublishResponse.class);
    }

    /**
     * 为已发布非子设备类型签发一型一密产品注册凭据（高敏，需 {@code credential:read} + {@code model:write}）。
     *
     * @param deviceTypeId   设备类型 ID
     * @param idempotencyKey 必填幂等键（同键重放遵循防静默轮换合同，返回 {@code productSecret=null, replayed=true}）
     * @return 产品凭据响应
     */
    public ThingModelDtos.ProductCredentialResponse issueProductCredential(UUID deviceTypeId, String idempotencyKey) {
        Objects.requireNonNull(deviceTypeId, "deviceTypeId 不能为空");
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("签发产品凭据必须提供非空 Idempotency-Key");
        }
        return transport.postWrite(
                "/api/open/v1/device-types/" + deviceTypeId + "/product-credential",
                idempotencyKey,
                null,
                ThingModelDtos.ProductCredentialResponse.class);
    }

    /**
     * 幂等声明式同步物模型并在需要时发布不可变版本（告别手工点击网页建模型）。
     *
     * <p>严格遵守平台不可变物模型演进契约：
     * <ul>
     *     <li>若 {@code typeKey} 已存在、已发布且最新版本等于 {@code spec.targetVersion()}，直接返回 {@code changed=false}（零写请求）；</li>
     *     <li>若 {@code typeKey} 已发布但目标版本不同，绝不再调用草稿态成员添加端点，直接通过
     *     {@code POST /thing-model-versions} 提交完整三段不可变快照发布新语义版本；</li>
     *     <li>若 {@code typeKey} 为草稿态或尚不存在，创建/补齐成员后调用 {@code POST /publish} 冻结发布。</li>
     * </ul>
     *
     * @param spec 声明式物模型规范
     * @return 同步后的设备类型与生效不可变模型版本结果
     */
    public SyncedDeviceType syncAndPublish(ThingModelSpec spec) {
        Objects.requireNonNull(spec, "物模型规范不能为空");
        Optional<ThingModelDtos.DeviceTypeSummary> existingOpt = findByTypeKey(spec.typeKey());
        if (existingOpt.isPresent()) {
            ThingModelDtos.DeviceTypeSummary existing = existingOpt.get();
            if ("PUBLISHED".equalsIgnoreCase(existing.status())) {
                if (Objects.equals(spec.targetVersion(), existing.latestModelVersionNumber())) {
                    return new SyncedDeviceType(
                            existing.id(),
                            existing.typeKey(),
                            existing.latestModelVersionId(),
                            existing.latestModelVersionNumber(),
                            false);
                }
                // 已发布设备类型演进必须直接走 /thing-model-versions 提交完整快照，严禁调用草稿态成员写接口
                ThingModelDtos.ThingModelVersionPublishResponse publishResp = publishNewVersion(
                        existing.id(),
                        new ThingModelDtos.PublishModelVersionRequest(
                                spec.targetVersion(),
                                spec.changeLevel(),
                                spec.toModelSnapshot()));
                ThingModelDtos.ThingModelVersionResponse ver = publishResp.version();
                return new SyncedDeviceType(
                        existing.id(),
                        existing.typeKey(),
                        ver.id(),
                        ver.versionNumber(),
                        !publishResp.replayed());
            }
            applyMembers(existing.id(), spec);
            ThingModelDtos.DeviceTypeSummary published = publishDeviceType(
                    existing.id(), "publish:" + spec.typeKey() + ":" + spec.targetVersion());
            return new SyncedDeviceType(
                    published.id(),
                    published.typeKey(),
                    published.latestModelVersionId(),
                    published.latestModelVersionNumber(),
                    true);
        }

        ThingModelDtos.DeviceTypeSummary created = createDeviceType(
                "create-type:" + spec.typeKey(),
                new ThingModelDtos.CreateDeviceTypeRequest(
                        spec.typeKey(),
                        spec.name(),
                        spec.deviceKind(),
                        spec.payloadProtocol(),
                        spec.networkType()));
        applyMembers(created.id(), spec);
        ThingModelDtos.DeviceTypeSummary published = publishDeviceType(
                created.id(), "publish:" + spec.typeKey() + ":" + spec.targetVersion());
        return new SyncedDeviceType(
                published.id(),
                published.typeKey(),
                published.latestModelVersionId(),
                published.latestModelVersionNumber(),
                true);
    }

    private void applyMembers(UUID deviceTypeId, ThingModelSpec spec) {
        for (ThingModelDtos.PropertyDefinitionRequest property : spec.properties()) {
            addProperty(deviceTypeId, property);
        }
        for (ThingModelDtos.EventDefinitionRequest event : spec.events()) {
            addEvent(deviceTypeId, event);
        }
        for (ThingModelDtos.CommandDefinitionRequest command : spec.commands()) {
            addCommand(deviceTypeId, command);
        }
    }

    /**
     * 声明式物模型同步结果。
     *
     * @param deviceTypeId   设备类型 ID
     * @param typeKey        设备类型键
     * @param modelVersionId 当前生效的不可变物模型版本 ID
     * @param modelVersion   当前生效的语义化版本号
     * @param changed        本次同步是否实际执行了创建或新版本发布变更
     */
    public record SyncedDeviceType(
            UUID deviceTypeId,
            String typeKey,
            UUID modelVersionId,
            String modelVersion,
            boolean changed) {
    }
}
