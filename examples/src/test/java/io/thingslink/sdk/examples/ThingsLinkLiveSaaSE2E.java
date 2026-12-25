package io.thingslink.sdk.examples;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.exception.ThingsLinkApiException;
import io.thingslink.sdk.core.exception.ThingsLinkIdempotencyConflictException;
import io.thingslink.sdk.core.exception.ThingsLinkQuotaExceededException;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.device.DeviceProvisioningClient;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.device.UplinkReceipt;
import io.thingslink.sdk.openapi.alarm.OpenAlarmDtos;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.error.ThingsLinkErrorCodes;
import io.thingslink.sdk.openapi.model.DeviceAccessProtocol;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.openapi.model.PropertyDataType;
import io.thingslink.sdk.openapi.model.PropertyDirection;
import io.thingslink.sdk.openapi.model.ThingModelChangeLevel;
import io.thingslink.sdk.openapi.model.ThingModelDtos;
import io.thingslink.sdk.openapi.provisioning.DeviceProvisioningDtos;
import io.thingslink.sdk.openapi.realtime.OpenRealtimeDtos;
import io.thingslink.sdk.openapi.util.DeviceMqttViewLocatorCodec;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import io.thingslink.sdk.receiver.mqtt.AppMqttReceiverClient;
import io.thingslink.sdk.receiver.realtime.RealtimeTicketReceiverClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 面向真实运行中 ThingsLink 后端的全量 42 开放端点与 5 大运行时闭环黑盒联调套件（仅由 {@code -Pe2e-live} Profile 触发）。
 *
 * <p>缺省必填环境变量 {@code THINGSLINK_E2E_BASE_URL} / {@code THINGSLINK_E2E_API_KEY} /
 * {@code THINGSLINK_E2E_PROJECT_KEY} 时通过 JUnit 5 {@link Assumptions} 优雅跳过，不影响离线与容器构建。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ThingsLinkLiveSaaSE2E {

    private LiveE2EEnvironment env;
    private LiveE2ESecretRedactionScanner scanner;
    private ThingsLinkClient primaryClient;
    private DeviceProvisioningClient provisioningClient;
    private ThingsLinkMqttDevice liveDevice;
    private AppMqttReceiverClient appMqttReceiver;

    private String meterTypeKey;
    private UUID meterTypeId;
    private UUID meterVersion10Id;
    private UUID meterVersion11Id;
    private UUID upgradeTargetDeviceId;
    private UUID meterDeviceId;
    private UUID meterActiveVersionId;
    private String meterDeviceKey;
    private OpenDeviceDtos.DeviceConnectionAccess meterAccess;

    private final AtomicInteger commandInvocations = new AtomicInteger();
    private final AtomicInteger propertySetInvocations = new AtomicInteger();

    @BeforeAll
    void setUpSuite() {
        this.env = LiveE2EEnvironment.fromSystemEnv();
        this.scanner = new LiveE2ESecretRedactionScanner();
        this.env.registerAllSecrets(scanner);
        this.scanner.assertDtoRedacted("LiveE2EEnvironment", env);
        if (env.isPrimaryConfigured()) {
            this.primaryClient = ThingsLinkClient.create(env.primaryClientConfig());
            this.provisioningClient = new DeviceProvisioningClient(
                    env.baseUrl(),
                    env.allowInsecureLoopback(),
                    Duration.ofSeconds(10),
                    Duration.ofSeconds(20),
                    2);
        }
    }

    @AfterAll
    void tearDownSuite() {
        closeQuietly(appMqttReceiver);
        closeQuietly(liveDevice);
        closeQuietly(provisioningClient);
        closeQuietly(primaryClient);
    }

    @Test
    @Order(1)
    void declarativeModelingImmutableGuardAndVersionEvolution() {
        assumePrimaryConfigured();
        String typeKey = env.runPrefix() + "_meter";
        this.meterTypeKey = typeKey;

        ThingModelDtos.EventDefinitionRequest overloadEvent = new ThingModelDtos.EventDefinitionRequest(
                "overload",
                "过载报警",
                EventLevel.WARNING,
                "电流超过阈值时上报的过载事件（草稿说明不应进入不可变快照）",
                0,
                List.of(new ThingModelDtos.EventParameterRequest(
                        "current", "实时电流", PropertyDataType.NUMBER, true, null, 0, null, null, null)));

        ThingModelSpec specV1 = ThingModelSpec.builder(typeKey, "E2E智能电表")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .targetVersion("1.0.0")
                .reportNumberProperty("voltage", "相电压", "V", 2, 0, 500)
                .reportSwitchProperty("relayClosed", "合闸状态")
                .downlinkNumberProperty("targetTemp", "目标温度", "C", 1, 0, 100)
                .event(overloadEvent)
                .command("switchRelay", "远程拉合闸",
                        "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
                        15)
                .build();

        // 1. 首次同步并发布 1.0.0
        ModelClient.SyncedDeviceType syncedV1 = primaryClient.models().syncAndPublish(specV1);
        scanner.assertDtoRedacted("SyncedDeviceType#v1", syncedV1);
        assertThat(syncedV1.changed()).isTrue();
        assertThat(syncedV1.modelVersion()).isEqualTo("1.0.0");
        assertThat(syncedV1.deviceTypeId()).isNotNull();
        assertThat(syncedV1.modelVersionId()).isNotNull();

        // 2. 二次同步同版本 -> 零写幂等（changed=false）
        ModelClient.SyncedDeviceType idempotentV1 = primaryClient.models().syncAndPublish(specV1);
        assertThat(idempotentV1.changed()).isFalse();
        assertThat(idempotentV1.deviceTypeId()).isEqualTo(syncedV1.deviceTypeId());
        assertThat(idempotentV1.modelVersionId()).isEqualTo(syncedV1.modelVersionId());

        // 3. 核验设备类型详情、草稿成员只读列表与不可变物模型快照详情
        ThingModelDtos.DeviceTypeSummary typeSummary = primaryClient.models().getDeviceType(syncedV1.deviceTypeId());
        assertThat(typeSummary.typeKey()).isEqualTo(typeKey);
        assertThat(typeSummary.status()).isEqualToIgnoringCase("PUBLISHED");

        List<ThingModelDtos.PropertyDefinitionResponse> props = primaryClient.models().listProperties(syncedV1.deviceTypeId());
        assertThat(props).extracting(ThingModelDtos.PropertyDefinitionResponse::propertyKey)
                .contains("voltage", "relayClosed", "targetTemp");

        List<ThingModelDtos.EventDefinitionResponse> evts = primaryClient.models().listEvents(syncedV1.deviceTypeId());
        assertThat(evts).extracting(ThingModelDtos.EventDefinitionResponse::eventKey)
                .contains("overload");

        List<ThingModelDtos.CommandDefinitionResponse> cmds = primaryClient.models().listCommands(syncedV1.deviceTypeId());
        assertThat(cmds).extracting(ThingModelDtos.CommandDefinitionResponse::commandKey)
                .contains("switchRelay");

        OpenDeviceDtos.DeviceModel modelV10 = primaryClient.devices().getModel(syncedV1.modelVersionId());
        assertThat(modelV10.versionId()).isEqualTo(syncedV1.modelVersionId());
        assertThat(modelV10.versionNumber()).isEqualTo("1.0.0");
        assertThat(modelV10.snapshot()).isNotNull();

        // 4. 裁决 2A 不可变断言：已发布 1.0.0 类型禁止再调用草稿态 addProperty（服务端返回 409 或 400）
        assertThatThrownBy(() -> primaryClient.models().addProperty(
                syncedV1.deviceTypeId(),
                ThingModelDtos.PropertyDefinitionRequest.text("illegal_after_publish", "禁止变更", PropertyDirection.REPORT)))
                .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                    scanner.assertThrowableRedacted("immutablePublishedTypeAddProperty", ex);
                    assertThat(ex.httpStatus()).isIn(400, 409);
                });

        // 5. 趁类型最新仍为 1.0.0 时先建一台待升级设备，保留 1.0.0 -> 1.1.0 真实绑定升级窗口
        String upgradeDeviceKey = env.runPrefix() + "_upg1";
        OpenDeviceDtos.DeviceRecord upgradeDevice = primaryClient.devices().create(
                "e2e-create:" + upgradeDeviceKey, syncedV1.deviceTypeId(), upgradeDeviceKey, "E2E待升级电表");
        assertThat(upgradeDevice.currentModelVersionId()).isEqualTo(syncedV1.modelVersionId());
        this.upgradeTargetDeviceId = upgradeDevice.id();

        // 6. 演进至 1.1.0（MINOR，新增属性且事件仍携带 description）-> 直走 POST /thing-model-versions
        ThingModelSpec specV11 = ThingModelSpec.builder(typeKey, "E2E智能电表")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .targetVersion("1.1.0")
                .changeLevel(ThingModelChangeLevel.MINOR)
                .reportNumberProperty("voltage", "相电压", "V", 2, 0, 500)
                .reportSwitchProperty("relayClosed", "合闸状态")
                .reportNumberProperty("power", "有功功率", "W", 2, 0, 100000)
                .downlinkNumberProperty("targetTemp", "目标温度", "C", 1, 0, 100)
                .event(overloadEvent)
                .command("switchRelay", "远程拉合闸",
                        "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
                        15)
                .build();

        ModelClient.SyncedDeviceType syncedV11 = primaryClient.models().syncAndPublish(specV11);
        scanner.assertDtoRedacted("SyncedDeviceType#v11", syncedV11);
        assertThat(syncedV11.changed()).isTrue();
        assertThat(syncedV11.modelVersion()).isEqualTo("1.1.0");
        assertThat(syncedV11.modelVersionId()).isNotEqualTo(syncedV1.modelVersionId());

        ThingModelDtos.ThingModelVersionPage versions =
                primaryClient.models().listThingModelVersions(syncedV1.deviceTypeId(), null, 20);
        assertThat(versions.items())
                .extracting(ThingModelDtos.ThingModelVersionSummary::versionNumber)
                .contains("1.1.0", "1.0.0");

        this.meterTypeId = syncedV1.deviceTypeId();
        this.meterVersion10Id = syncedV1.modelVersionId();
        this.meterVersion11Id = syncedV11.modelVersionId();
        scanner.recordAndVerifyLog("modelEvolution",
                "物模型演进完成 [typeKey=" + typeKey + ", v10=" + meterVersion10Id + ", v11=" + meterVersion11Id + "]");
    }

    @Test
    @Order(2)
    void deviceOnboardingDirectoryUpdateBindingUpgradeAndProvisioning() {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(meterTypeId != null && meterVersion10Id != null && meterVersion11Id != null,
                "前置建模场景未执行，跳过设备建档与动态注册");

        // 1. 幂等建档
        this.meterDeviceKey = env.runPrefix() + "_m1";
        String createIdemKey = "e2e-create:" + meterDeviceKey;
        OpenDeviceDtos.DeviceRecord created = primaryClient.devices().create(
                createIdemKey, meterTypeId, meterDeviceKey, "E2E电表1");
        OpenDeviceDtos.DeviceRecord replayedCreate = primaryClient.devices().create(
                createIdemKey, meterTypeId, meterDeviceKey, "E2E电表1");
        assertThat(replayedCreate.id()).isEqualTo(created.id());
        this.meterDeviceId = created.id();
        this.meterActiveVersionId = created.currentModelVersionId() != null
                ? created.currentModelVersionId() : meterVersion11Id;

        // 2. 设备目录分页、listAll 游标遍历、详情查询与元数据更新
        OpenDeviceDtos.DevicePage firstPage = primaryClient.devices().list(null, null, 20);
        assertThat(firstPage.items()).isNotNull();

        List<UUID> walkedIds = new ArrayList<>();
        for (OpenDeviceDtos.DeviceItem item : primaryClient.devices().listAll(null, 2)) {
            walkedIds.add(item.deviceId());
        }
        assertThat(walkedIds).contains(meterDeviceId);

        OpenDeviceDtos.DeviceDetail detail = primaryClient.devices().get(meterDeviceId);
        assertThat(detail.deviceId()).isEqualTo(meterDeviceId);

        OpenDeviceDtos.DeviceRecord updated = primaryClient.devices().update(
                meterDeviceId,
                new OpenDeviceDtos.UpdateDeviceRequest("E2E电表1-已更新", "黑盒联调更新说明", "A栋配电间"));
        assertThat(updated.name()).isEqualTo("E2E电表1-已更新");
        assertThat(updated.description()).isEqualTo("黑盒联调更新说明");
        assertThat(updated.location()).isEqualTo("A栋配电间");
        assertThat(updated.deviceKey()).isEqualTo(meterDeviceKey);

        // 3. 显式物模型绑定升级（1.0.0 -> 1.1.0）、同 transitionKey 幂等重放与过期 CAS 409 冲突
        if (upgradeTargetDeviceId != null) {
            UUID transitionKey = UuidV7Generator.generate();
            OpenDeviceDtos.ThingModelBindingTransition upgraded = primaryClient.devices().upgradeModelBinding(
                    upgradeTargetDeviceId, meterVersion10Id, meterVersion11Id, transitionKey);
            assertThat(upgraded.transitionType()).isEqualTo("UPGRADE");
            assertThat(upgraded.fromVersionId()).isEqualTo(meterVersion10Id);
            assertThat(upgraded.toVersionId()).isEqualTo(meterVersion11Id);
            assertThat(primaryClient.devices().get(upgradeTargetDeviceId).currentModelVersionId())
                    .isEqualTo(meterVersion11Id);

            // 同 transitionKey 重放保持幂等成功
            OpenDeviceDtos.ThingModelBindingTransition replayedUpgrade = primaryClient.devices().upgradeModelBinding(
                    upgradeTargetDeviceId, meterVersion10Id, meterVersion11Id, transitionKey);
            assertThat(replayedUpgrade.toVersionId()).isEqualTo(meterVersion11Id);

            // 使用过期 expectedCurrentVersionId + 新 transitionKey 必须返回 409 CAS 冲突
            assertThatThrownBy(() -> primaryClient.devices().upgradeModelBinding(
                    upgradeTargetDeviceId, meterVersion10Id, meterVersion11Id, UuidV7Generator.generate()))
                    .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                        scanner.assertThrowableRedacted("staleUpgradeBindingCas", ex);
                        assertThat(ex.httpStatus()).isEqualTo(409);
                    });
        }

        // 4. 获取连接参数并验证脱敏
        OpenDeviceDtos.DeviceConnectionAccess access = primaryClient.devices().getConnectionAccess(meterDeviceId);
        assertThat(access.accessToken()).isNotBlank();
        assertThat(access.projectKey()).isNotBlank();
        scanner.registerSecret("deviceAccessToken", access.accessToken());
        scanner.registerSecret("deviceProjectSecret", access.projectKey());
        scanner.assertDtoRedacted("DeviceConnectionAccess", access);
        this.meterAccess = access;

        // 5. 一型一密防静默轮换合同：首次签发返回 productSecret + replayed=false；同键重放返回 null + replayed=true
        String credIdemKey = "e2e-prod-cred:" + env.runPrefix();
        ThingModelDtos.ProductCredentialResponse firstCred =
                primaryClient.models().issueProductCredential(meterTypeId, credIdemKey);
        assertThat(firstCred.productKey()).isNotBlank();
        assertThat(firstCred.productSecret()).isNotBlank();
        assertThat(firstCred.replayed()).isFalse();
        scanner.registerSecret("productSecret", firstCred.productSecret());
        scanner.assertDtoRedacted("ProductCredentialResponse#first", firstCred);

        ThingModelDtos.ProductCredentialResponse replayedCred =
                primaryClient.models().issueProductCredential(meterTypeId, credIdemKey);
        assertThat(replayedCred.productKey()).isEqualTo(firstCred.productKey());
        assertThat(replayedCred.productSecret()).isNull();
        assertThat(replayedCred.replayed()).isTrue();
        scanner.assertDtoRedacted("ProductCredentialResponse#replay", replayedCred);

        // 6. 使用首次获得的 productSecret 动态注册第 2 台设备，实证重放未静默轮换旧密钥
        String dynamicDeviceKey = env.runPrefix() + "_m2";
        DeviceProvisioningDtos.DeviceRegistrationResponse regResp = provisioningClient.registerByProductKey(
                env.projectKey(), firstCred.productKey(), firstCred.productSecret(), dynamicDeviceKey);
        assertThat(regResp.deviceId()).isNotNull();
        assertThat(regResp.accessToken()).isNotBlank();
        scanner.registerSecret("dynamicDeviceAccessToken", regResp.accessToken());
        scanner.assertDtoRedacted("DeviceRegistrationResponse", regResp);

        // 7. Project-Key 动态取证（POST /device/v1/certificate）
        String certSecret = env.projectKeySecret().orElse(access.projectKey());
        DeviceProvisioningDtos.DeviceCertificateResponse certResp = provisioningClient.fetchCertificate(
                certSecret, env.runPrefix() + "_cert1", meterTypeKey, null);
        assertThat(certResp.isSuccess()).isTrue();
        assertThat(certResp.device()).isNotNull();
        assertThat(certResp.device().accessToken()).isNotBlank();
        scanner.registerSecret("certificateAccessToken", certResp.device().accessToken());
        scanner.assertDtoRedacted("DeviceCertificateDevice", certResp.device());
        scanner.assertDtoRedacted("DeviceCertificateResponse", certResp);

        // 8. 若配置了授权产品识别码，额外实测 POST /api/v1/emqx/register-by-product-identifier
        if (env.productIdentifier().isPresent()) {
            DeviceProvisioningDtos.DeviceRegistrationResponse pidResp = provisioningClient.registerByProductIdentifier(
                    env.projectKey(),
                    env.productIdentifier().get(),
                    firstCred.productSecret(),
                    env.runPrefix() + "_pid1");
            assertThat(pidResp.deviceId()).isNotNull();
            assertThat(pidResp.accessToken()).isNotBlank();
            scanner.registerSecret("productIdentifierAccessToken", pidResp.accessToken());
            scanner.assertDtoRedacted("ProductIdentifierRegistrationResponse", pidResp);
        }
    }

    @Test
    @Order(3)
    void deviceMqttPersistedReceiptQueryCurrentValuesAndHistory() throws Exception {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(meterDeviceId != null && meterAccess != null, "前置设备建档未执行，跳过设备 MQTT 联调");

        String brokerUri = env.resolveDeviceBrokerUri(meterAccess);
        this.liveDevice = ThingsLinkMqttDevice.builder()
                .brokerUri(brokerUri)
                .allowInsecurePlainMqtt(env.allowPlainMqtt())
                .projectKey(env.projectKey())
                .projectSecret(meterAccess.projectKey())
                .deviceKey(meterDeviceKey)
                .accessToken(meterAccess.accessToken())
                .modelVersion("1.1.0")
                .onCommand("switchRelay", ctx -> {
                    commandInvocations.incrementAndGet();
                    ctx.replyAck();
                    boolean on = ctx.input().path("on").asBoolean(false);
                    ctx.replySuccess(Map.of("relayClosed", on));
                })
                .onPropertySet(ctx -> {
                    propertySetInvocations.incrementAndGet();
                    ctx.replyAck();
                    ctx.replySuccess(Map.of("applied", true));
                })
                .build();

        liveDevice.connectAndAwaitReady(Duration.ofSeconds(15));
        assertThat(liveDevice.isReady()).isTrue();

        UplinkReceipt propReceipt = liveDevice.reportProperties(Map.of(
                "voltage", new BigDecimal("220.50"),
                "relayClosed", true
        )).awaitPersisted(Duration.ofSeconds(15));
        assertThat(propReceipt.isPersisted()).isTrue();
        assertThat(liveDevice.inflightCount()).isZero();

        // 主动发送 up/uplink/receipt/query 补查回执验证无异常
        liveDevice.queryUplinkReceipt(propReceipt.messageId(), "1.1.0", "PROPERTY");

        // 轮询北向当前值查询确认 VALUE 与高精度十进制数值一致
        OpenDeviceDtos.PropertyValueItem voltageItem = pollUntil(Duration.ofSeconds(12), () -> {
            OpenDeviceDtos.CurrentValuesResponse resp = primaryClient.devices().queryCurrentValues(
                    new OpenDeviceDtos.CurrentValuesRequest(List.of(
                            new OpenDeviceDtos.CurrentDeviceQuery(
                                    meterDeviceId, meterActiveVersionId, List.of("voltage")))));
            if (resp.devices().isEmpty()) {
                return Optional.empty();
            }
            OpenDeviceDtos.DeviceCurrentValues devVals = resp.devices().getFirst();
            return devVals.values().stream()
                    .filter(v -> "voltage".equals(v.propertyKey()) && v.hasValue())
                    .findFirst();
        });
        assertThat(voltageItem.state()).isEqualTo("VALUE");
        assertThat(voltageItem.decimalValue()).isPresent();
        assertThat(voltageItem.decimalValue().get()).isEqualByComparingTo(new BigDecimal("220.50"));

        // 查询属性历史接口返回 200 结构正常
        Instant now = Instant.now();
        OpenDeviceDtos.PropertyHistoryResult history = primaryClient.devices().getHistory(
                meterDeviceId,
                meterActiveVersionId,
                "voltage",
                now.minusSeconds(300),
                now.plusSeconds(60),
                "RAW",
                "AVG");
        assertThat(history).isNotNull();
        assertThat(history.points()).isNotNull();
    }

    @Test
    @Order(4)
    void authenticatedTimeSyncSixKeyRuntimeLogsAndEventHistory() throws Exception {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(liveDevice != null && liveDevice.isReady(), "前置设备 MQTT 连接未就绪，跳过授时与事件联调");

        // 1. 认证授时
        DeviceProvisioningDtos.DeviceTimeResponse timeResp = liveDevice.syncPlatformTime(Duration.ofSeconds(10));
        assertThat(timeResp.requestId()).matches("^[0-9a-f]{32}$");
        assertThat(Math.abs(timeResp.serverTimeMs() - System.currentTimeMillis()))
                .isLessThan(Duration.ofHours(1).toMillis());

        // 2. 运行日志（occurredAt == null 严格 6 键闭集）
        liveDevice.reportRuntimeLogs(
                UUID.randomUUID(),
                List.of(DeviceProvisioningDtos.DeviceRuntimeLogEntry.of(
                        1L, 1000L, null, "INFO", "e2e", "smoke")));

        // 3. 独立逐次事件上报 + PERSISTED + 北向列表与详情核验
        UplinkReceipt evtReceipt = liveDevice.reportEvent("overload", Map.of("current", new BigDecimal("64.5")))
                .awaitPersisted(Duration.ofSeconds(15));
        assertThat(evtReceipt.isPersisted()).isTrue();

        OpenDeviceDtos.DeviceEventPage page = pollUntil(Duration.ofSeconds(12), () -> {
            OpenDeviceDtos.DeviceEventPage candidate = primaryClient.devices().listEvents(
                    meterDeviceId, "overload", null, null, null, 20);
            boolean found = candidate.items().stream().anyMatch(item -> evtReceipt.messageId().equals(item.messageId()));
            return found ? Optional.of(candidate) : Optional.empty();
        });
        assertThat(page.retentionDays()).isEqualTo(90);

        OpenDeviceDtos.DeviceEventItem detail = primaryClient.devices().getEvent(meterDeviceId, evtReceipt.messageId());
        assertThat(detail.messageId()).isEqualTo(evtReceipt.messageId());
        assertThat(detail.eventKey()).isEqualTo("overload");
        assertThat(detail.params().path("current").decimalValue()).isEqualByComparingTo(new BigDecimal("64.5"));
    }

    @Test
    @Order(5)
    void idempotentCommandRecoveryConflictDesiredPropertyExecutionAndAlarmQuery() throws Exception {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(liveDevice != null && liveDevice.isReady(), "前置设备 MQTT 连接未就绪，跳过命令与期望属性联调");

        // 1. 下发命令并等待设备回复进入 SUCCEEDED 终态
        int invocationsBefore = commandInvocations.get();
        String cmdIdemKey = "e2e-cmd:" + UuidV7Generator.generate();
        OpenCommandDtos.CommandResult submitted = primaryClient.commands().submitAndRecover(
                meterDeviceId, cmdIdemKey, "switchRelay", Map.of("on", true));
        assertThat(submitted.commandId()).isNotNull();

        OpenCommandDtos.CommandResult completed = pollUntil(Duration.ofSeconds(15), () -> {
            OpenCommandDtos.CommandResult current = primaryClient.commands().get(meterDeviceId, submitted.commandId());
            return current.isTerminal() ? Optional.of(current) : Optional.empty();
        });
        assertThat(completed.status()).isEqualTo("SUCCEEDED");
        assertThat(commandInvocations.get()).isEqualTo(invocationsBefore + 1);

        // 2. 按幂等键恢复查询应返回同一 commandId；复用同键改参必须抛出 409 / 10009 冲突异常
        OpenCommandDtos.CommandResult recoveredByKey =
                primaryClient.commands().getByIdempotencyKey(meterDeviceId, cmdIdemKey);
        assertThat(recoveredByKey.commandId()).isEqualTo(submitted.commandId());

        assertThatThrownBy(() -> primaryClient.commands().submit(
                meterDeviceId, cmdIdemKey, "switchRelay", Map.of("on", false)))
                .isInstanceOfSatisfying(ThingsLinkIdempotencyConflictException.class, ex -> {
                    scanner.assertThrowableRedacted("commandIdempotencyConflict", ex);
                    assertThat(ex.httpStatus()).isEqualTo(409);
                    assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.IDEMPOTENCY_CONFLICT);
                });

        // 3. 下发期望属性（202 同事务受理）并实证真实设备收到 down/property/set 回调执行
        int propSetBefore = propertySetInvocations.get();
        String propSetIdemKey = "e2e-pset:" + UuidV7Generator.generate();
        OpenCommandDtos.PropertySetAccepted accepted = primaryClient.commands().setProperties(
                meterDeviceId, propSetIdemKey, meterActiveVersionId, Map.of("targetTemp", new BigDecimal("25.5")));
        assertThat(accepted.kind()).isEqualTo("DOWNLINK");
        assertThat(accepted.operationId()).isNotNull();
        assertThat(accepted.commandId()).isNotNull();

        Integer observedPropSetCount = pollUntil(Duration.ofSeconds(15), () -> {
            int count = propertySetInvocations.get();
            return count >= propSetBefore + 1 ? Optional.of(count) : Optional.empty();
        });
        assertThat(observedPropSetCount).isGreaterThanOrEqualTo(propSetBefore + 1);

        // 4. 告警全状态分页查询返回 200 结构正常
        OpenAlarmDtos.AlarmPage alarms = primaryClient.alarms().query(
                OpenAlarmDtos.AlarmQueryRequest.allStates(
                        List.of(new OpenAlarmDtos.AlarmQueryDevice(meterDeviceId, meterActiveVersionId)),
                        null,
                        20));
        assertThat(alarms).isNotNull();
        assertThat(alarms.items()).isNotNull();
    }

    @Test
    @Order(6)
    void gatewaySubDeviceTopologyProxyBatchReportAndIdempotentUnbind() throws Exception {
        assumePrimaryConfigured();

        // 1. 网关类型省略 payloadProtocol 实证自动推导 STANDARD_GATEWAY 被真实服务端接受
        ThingModelSpec gwSpec = ThingModelSpec.builder(env.runPrefix() + "_gw", "E2E工业网关")
                .gatewayDevice()
                .networkType(NetworkType.ETHERNET)
                .reportSwitchProperty("onlineFlag", "网关状态")
                .build();
        ThingModelSpec subSpec = ThingModelSpec.builder(env.runPrefix() + "_sub", "E2E子电表")
                .subDevice()
                .networkType(NetworkType.RS485)
                .reportNumberProperty("voltage", "子设备电压", "V", 1, 0, 500)
                .build();

        ModelClient.SyncedDeviceType gwType = primaryClient.models().syncAndPublish(gwSpec);
        ModelClient.SyncedDeviceType subType = primaryClient.models().syncAndPublish(subSpec);

        String gwDeviceKey = env.runPrefix() + "_gw1";
        String subDeviceKey = env.runPrefix() + "_sub1";
        OpenDeviceDtos.DeviceRecord gwDevice = primaryClient.devices().create(
                "e2e-gw-dev:" + env.runPrefix(), gwType.deviceTypeId(), gwDeviceKey, "E2E网关1");
        OpenDeviceDtos.DeviceRecord subDevice = primaryClient.devices().create(
                "e2e-sub-dev:" + env.runPrefix(), subType.deviceTypeId(), subDeviceKey, "E2E子设备1");
        UUID subModelVersionId = subDevice.currentModelVersionId() != null
                ? subDevice.currentModelVersionId() : subType.modelVersionId();

        // 2. 绑定网关与子设备拓扑
        OpenDeviceDtos.DeviceTopology topo = primaryClient.devices().bindTopology(gwDevice.id(), subDevice.id());
        assertThat(topo.gatewayDeviceId()).isEqualTo(gwDevice.id());
        assertThat(topo.subDeviceId()).isEqualTo(subDevice.id());
        assertThat(topo.unboundAt()).isNull();

        // 3. 网关 MQTT 连入并执行子设备登录 -> 批量代报属性 -> 北向核验落库 -> 子设备登出
        OpenDeviceDtos.DeviceConnectionAccess gwAccess = primaryClient.devices().getConnectionAccess(gwDevice.id());
        scanner.registerSecret("gatewayAccessToken", gwAccess.accessToken());
        scanner.registerSecret("gatewayProjectSecret", gwAccess.projectKey());
        scanner.assertDtoRedacted("GatewayConnectionAccess", gwAccess);

        try (ThingsLinkMqttDevice gwMqtt = ThingsLinkMqttDevice.builder()
                .brokerUri(env.resolveDeviceBrokerUri(gwAccess))
                .allowInsecurePlainMqtt(env.allowPlainMqtt())
                .projectKey(env.projectKey())
                .projectSecret(gwAccess.projectKey())
                .deviceKey(gwDeviceKey)
                .accessToken(gwAccess.accessToken())
                .modelVersion("1.0.0")
                .build()) {
            gwMqtt.connectAndAwaitReady(Duration.ofSeconds(15));
            gwMqtt.subDeviceLogin(subDeviceKey);
            gwMqtt.reportSubDeviceBatch(List.of(new ThingsLinkMqttDevice.SubDeviceBatchItem(
                    null, subDeviceKey, Instant.now(), Map.of("voltage", new BigDecimal("218.5")), "1.0.0")));

            OpenDeviceDtos.PropertyValueItem subVoltage = pollUntil(Duration.ofSeconds(15), () -> {
                OpenDeviceDtos.CurrentValuesResponse resp = primaryClient.devices().queryCurrentValues(
                        new OpenDeviceDtos.CurrentValuesRequest(List.of(
                                new OpenDeviceDtos.CurrentDeviceQuery(
                                        subDevice.id(), subModelVersionId, List.of("voltage")))));
                if (resp.devices().isEmpty()) {
                    return Optional.empty();
                }
                return resp.devices().getFirst().values().stream()
                        .filter(v -> "voltage".equals(v.propertyKey()) && v.hasValue())
                        .findFirst();
            });
            assertThat(subVoltage.decimalValue()).isPresent();
            assertThat(subVoltage.decimalValue().get()).isEqualByComparingTo(new BigDecimal("218.5"));

            gwMqtt.subDeviceLogout(subDeviceKey);
        }

        // 4. 连续两次解绑均应幂等成功（HTTP 204）
        primaryClient.devices().unbindTopology(subDevice.id());
        primaryClient.devices().unbindTopology(subDevice.id());
    }

    @Test
    @Order(7)
    void realtimeLocatorAppMqttMultiFamilyAndDualProtocolTickets() throws Exception {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(liveDevice != null && liveDevice.isReady() && meterDeviceId != null,
                "前置设备 MQTT 连接未就绪，跳过实时通道联调");

        // 1. 公开定位符字节一致性校验：服务端返回必须与本地编解码完全一致
        OpenRealtimeDtos.DeviceApplicationMqttLocator locator =
                primaryClient.realtime().getDeviceApplicationMqttLocator(meterDeviceId);
        assertThat(locator.deviceId()).isEqualTo(meterDeviceId);
        assertThat(locator.deviceViewToken()).isEqualTo(DeviceMqttViewLocatorCodec.encode(meterDeviceId));

        // 2. App MQTT 多消息族（ATTRIBUTES + EVENT + COMMAND_REPLY）实收校验
        ThingsLinkEventDispatcher appDispatcher = new ThingsLinkEventDispatcher();
        CountDownLatch attrLatch = new CountDownLatch(1);
        CountDownLatch eventLatch = new CountDownLatch(1);
        CountDownLatch cmdReplyLatch = new CountDownLatch(1);
        AtomicReference<BigDecimal> receivedVoltage = new AtomicReference<>();

        appDispatcher.onPropertyReport(msg -> {
            if (meterDeviceId.equals(msg.deviceId())) {
                BigDecimal v = msg.decimalValue("voltage");
                if (v != null && v.compareTo(new BigDecimal("223.45")) == 0) {
                    receivedVoltage.set(v);
                    attrLatch.countDown();
                }
            }
        });
        appDispatcher.onDeviceEvent(evt -> {
            if (meterDeviceId.equals(evt.deviceId()) && "overload".equals(evt.eventKey())) {
                eventLatch.countDown();
            }
        });
        appDispatcher.onCommandReply(reply -> {
            if (meterDeviceId.equals(reply.deviceId()) && "switchRelay".equals(reply.commandKey())) {
                cmdReplyLatch.countDown();
            }
        });

        boolean appMqttEnabled = true;
        try {
            this.appMqttReceiver = AppMqttReceiverClient.fromApiKeyClient(
                    primaryClient,
                    appDispatcher,
                    true,
                    env.appMqttBrokerOverride(),
                    env.allowPlainMqtt(),
                    null);
            OpenRealtimeDtos.ApplicationMqttCredentials creds = primaryClient.realtime().getApplicationMqttCredentials();
            scanner.registerSecret("projectViewSecret", creds.projectViewSecret());
            scanner.assertDtoRedacted("ApplicationMqttCredentials", creds);

            appMqttReceiver.start();
            assertThat(appMqttReceiver.isConnected()).isTrue();

            // 触发 ATTRIBUTES、EVENT、COMMAND_REPLY 三类真实推送
            liveDevice.reportProperties(Map.of("voltage", new BigDecimal("223.45")))
                    .awaitPersisted(Duration.ofSeconds(15));
            liveDevice.reportEvent("overload", Map.of("current", new BigDecimal("66.8")))
                    .awaitPersisted(Duration.ofSeconds(15));
            primaryClient.commands().submitAndRecover(
                    meterDeviceId, "e2e-appmqtt-cmd:" + UuidV7Generator.generate(), "switchRelay", Map.of("on", true));

            assertThat(attrLatch.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(receivedVoltage.get()).isEqualByComparingTo(new BigDecimal("223.45"));
            assertThat(eventLatch.await(15, TimeUnit.SECONDS)).isTrue();
            assertThat(cmdReplyLatch.await(15, TimeUnit.SECONDS)).isTrue();
        } catch (ThingsLinkApiException apiError) {
            scanner.assertThrowableRedacted("appMqttInit", apiError);
            if (apiError.httpStatus() == 503 || apiError.errorCode() == ThingsLinkErrorCodes.INTEGRATION_NOT_ENABLED) {
                appMqttEnabled = false;
            } else {
                throw apiError;
            }
        }

        // 3. 短期实时票据 WS 与 MQTT 双协议建连、真实属性帧实收与优雅关闭验证
        boolean wsEnabled = verifyRealtimeTicketProtocol(
                OpenRealtimeDtos.RealtimeTicketProtocol.WS, new BigDecimal("224.56"));
        boolean mqttTicketEnabled = verifyRealtimeTicketProtocol(
                OpenRealtimeDtos.RealtimeTicketProtocol.MQTT, new BigDecimal("225.67"));
        Assumptions.assumeTrue(appMqttEnabled || wsEnabled || mqttTicketEnabled,
                "目标环境均未启用 App MQTT 与实时票据能力 (503 / 80002)，跳过实时通道实测");
    }

    @Test
    @Order(8)
    void accessConfigurationCasConflictDisableAndReEnable() {
        assumePrimaryConfigured();
        Assumptions.assumeTrue(meterDeviceId != null, "前置设备建档未执行，跳过接入配置启停联调");

        OpenDeviceDtos.DeviceAccessConfig cfg = primaryClient.devices().getAccessConfig(meterDeviceId);
        assertThat(cfg.enabled()).isTrue();
        assertThat(cfg.configVersion()).isNotBlank();

        // 1. 伪造错误版本号必须触发 409 CAS 冲突
        assertThatThrownBy(() -> primaryClient.devices().updateAccessConfig(
                meterDeviceId, "999999", DeviceAccessProtocol.MQTT, false))
                .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                    scanner.assertThrowableRedacted("accessConfigCasConflict", ex);
                    assertThat(ex.httpStatus()).isEqualTo(409);
                });

        // 2. 使用真实版本号停用接入并校验持久化状态（服务端同步触发物理踢线）
        OpenDeviceDtos.DeviceAccessConfig disabled = primaryClient.devices().updateAccessConfig(
                meterDeviceId, cfg.configVersion(), DeviceAccessProtocol.MQTT, false);
        assertThat(disabled.enabled()).isFalse();
        assertThat(primaryClient.devices().getAccessConfig(meterDeviceId).enabled()).isFalse();

        // 3. 使用更新后的新版本号重新启用接入恢复干净状态
        OpenDeviceDtos.DeviceAccessConfig reenabled = primaryClient.devices().updateAccessConfig(
                meterDeviceId, disabled.configVersion(), DeviceAccessProtocol.MQTT, true);
        assertThat(reenabled.enabled()).isTrue();
    }

    @Test
    @Order(9)
    void commercialGatesZeroTrustSubsetAndCrossProjectIsolationRedTeamChecks() {
        Assumptions.assumeTrue(env.hasBaseUrl() && env.hasAnyCommercialOrSubsetKey(),
                "未配置商业门控、子集 Key 或跨项目 Key 可选环境变量，跳过红队验收");

        // 1. FREE 档商业能力门控（403 / 50062）
        if (env.freeApiKey().isPresent()) {
            try (ThingsLinkClient freeClient = ThingsLinkClient.create(env.clientConfigForKey(env.freeApiKey().get()))) {
                assertThatThrownBy(() -> freeClient.devices().list(null, null, 10))
                        .isInstanceOfSatisfying(ThingsLinkQuotaExceededException.class, ex -> {
                            scanner.assertThrowableRedacted("freePlanGate", ex);
                            assertThat(ex.httpStatus()).isEqualTo(403);
                            assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.COMMERCIAL_CAPABILITY_REQUIRED);
                            assertThat(ex.reason())
                                    .isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.PLAN_CAPABILITY_OR_PAYG_DENIED);
                        });
            }
        }

        // 2. 按量钱包欠费停服门控（409 / 50067 / PAYG_WALLET_PAUSED / retryable=false）
        if (env.pausedApiKey().isPresent()) {
            try (ThingsLinkClient pausedClient = ThingsLinkClient.create(env.clientConfigForKey(env.pausedApiKey().get()))) {
                assertThatThrownBy(() -> pausedClient.devices().create(
                        "e2e-paused:" + UuidV7Generator.generate(), null, env.runPrefix() + "_paused", "PausedDevice"))
                        .isInstanceOfSatisfying(ThingsLinkQuotaExceededException.class, ex -> {
                            scanner.assertThrowableRedacted("pausedWalletGate", ex);
                            assertThat(ex.httpStatus()).isEqualTo(409);
                            assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.USAGE_PAUSED);
                            assertThat(ex.reason())
                                    .isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.PAYG_WALLET_PAUSED);
                            assertThat(ex.retryable()).isFalse();
                        });
            }
        }

        // 3. 零信任子集 Key（裁决 1A 负向越界强拒 + 正向白名单内设备 200 放行）
        if (env.subsetApiKey().isPresent()) {
            UUID targetTypeId = meterTypeId != null ? meterTypeId : UuidV7Generator.generate();
            try (ThingsLinkClient subsetClient = ThingsLinkClient.create(env.clientConfigForKey(env.subsetApiKey().get()))) {
                assertThatThrownBy(() -> subsetClient.models().issueProductCredential(
                        targetTypeId, "e2e-subset-cred:" + UuidV7Generator.generate()))
                        .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                            scanner.assertThrowableRedacted("subsetProductCredential", ex);
                            assertThat(ex.httpStatus()).isEqualTo(403);
                            assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.OPEN_API_SCOPE_OR_ROUTE_DENIED);
                        });

                assertThatThrownBy(() -> subsetClient.realtime().getApplicationMqttIdentity())
                        .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                            scanner.assertThrowableRedacted("subsetAppMqttIdentity", ex);
                            assertThat(ex.httpStatus()).isEqualTo(403);
                            assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.OPEN_API_SCOPE_OR_ROUTE_DENIED);
                        });

                if (env.subsetOutsideDeviceId().isPresent()) {
                    UUID outsideId = env.subsetOutsideDeviceId().get();
                    assertThatThrownBy(() -> subsetClient.devices().get(outsideId))
                            .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                                scanner.assertThrowableRedacted("subsetOutsideDevice", ex);
                                assertThat(ex.httpStatus()).isEqualTo(403);
                                assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.OPEN_API_SCOPE_OR_ROUTE_DENIED);
                            });
                }

                // 裁决 1A 正向验证：白名单内设备允许读取详情、接入配置、连接参数与定位符
                if (env.subsetAllowedDeviceId().isPresent()) {
                    UUID allowedId = env.subsetAllowedDeviceId().get();
                    assertThat(subsetClient.devices().get(allowedId).deviceId()).isEqualTo(allowedId);
                    assertThat(subsetClient.devices().getAccessConfig(allowedId)).isNotNull();
                    OpenDeviceDtos.DeviceConnectionAccess allowedAccess =
                            subsetClient.devices().getConnectionAccess(allowedId);
                    scanner.registerSecret("subsetAllowedAccessToken", allowedAccess.accessToken());
                    scanner.registerSecret("subsetAllowedProjectSecret", allowedAccess.projectKey());
                    scanner.assertDtoRedacted("SubsetAllowedConnectionAccess", allowedAccess);
                    assertThat(subsetClient.realtime().getDeviceApplicationMqttLocator(allowedId).deviceId())
                            .isEqualTo(allowedId);
                }
            }
        }

        // 4. 设备配额满额零重试短路（429 / 30035 / DEVICE_LIMIT_REACHED / retryable=false）
        if (env.quotaFullApiKey().isPresent()) {
            try (ThingsLinkClient quotaClient = ThingsLinkClient.create(env.clientConfigForKey(env.quotaFullApiKey().get()))) {
                assertThatThrownBy(() -> quotaClient.devices().create(
                        "e2e-quota:" + UuidV7Generator.generate(), null, env.runPrefix() + "_qf", "QuotaFullDevice"))
                        .isInstanceOfSatisfying(ThingsLinkQuotaExceededException.class, ex -> {
                            scanner.assertThrowableRedacted("quotaFullGate", ex);
                            assertThat(ex.httpStatus()).isEqualTo(429);
                            assertThat(ex.errorCode()).isEqualTo(ThingsLinkErrorCodes.DEVICE_QUOTA_EXCEEDED);
                            assertThat(ex.reason())
                                    .isEqualTo(ThingsLinkQuotaExceededException.QuotaReason.DEVICE_LIMIT_REACHED);
                            assertThat(ex.retryable()).isFalse();
                        });
            }
        }

        // 5. 跨项目零可见性隔离：项目 B Key 访问项目 A 的设备与物模型类型均返 404/403
        if (env.otherProjectApiKey().isPresent()) {
            UUID projectADeviceId = meterDeviceId != null ? meterDeviceId : UuidV7Generator.generate();
            UUID projectATypeId = meterTypeId != null ? meterTypeId : UuidV7Generator.generate();
            try (ThingsLinkClient otherClient = ThingsLinkClient.create(
                    env.clientConfigForKey(env.otherProjectApiKey().get()))) {
                assertThatThrownBy(() -> otherClient.devices().get(projectADeviceId))
                        .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                            scanner.assertThrowableRedacted("crossProjectDeviceRead", ex);
                            assertThat(ex.httpStatus()).isIn(403, 404);
                        });
                assertThatThrownBy(() -> otherClient.models().getDeviceType(projectATypeId))
                        .isInstanceOfSatisfying(ThingsLinkApiException.class, ex -> {
                            scanner.assertThrowableRedacted("crossProjectDeviceTypeRead", ex);
                            assertThat(ex.httpStatus()).isIn(403, 404);
                        });
            }
        }
    }

    private boolean verifyRealtimeTicketProtocol(
            OpenRealtimeDtos.RealtimeTicketProtocol protocol,
            BigDecimal probeVoltage) throws InterruptedException {
        ThingsLinkInboundEvent.EventChannel expectedChannel =
                protocol == OpenRealtimeDtos.RealtimeTicketProtocol.WS
                        ? ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_WS
                        : ThingsLinkInboundEvent.EventChannel.REALTIME_TICKET_MQTT;
        ThingsLinkEventDispatcher dispatcher = new ThingsLinkEventDispatcher();
        CountDownLatch receivedLatch = new CountDownLatch(1);
        AtomicReference<ThingsLinkInboundEvent.PropertyReportMessage> receivedEvent = new AtomicReference<>();
        dispatcher.onPropertyReport(msg -> {
            if (expectedChannel == msg.channel() && meterDeviceId.equals(msg.deviceId())) {
                BigDecimal voltage = msg.decimalValue("voltage");
                if (voltage != null && voltage.compareTo(probeVoltage) == 0) {
                    receivedEvent.set(msg);
                    receivedLatch.countDown();
                }
            }
        });

        RealtimeTicketReceiverClient ticketClient = null;
        try {
            ticketClient = new RealtimeTicketReceiverClient(
                    primaryClient,
                    protocol,
                    List.of(new OpenDeviceDtos.CurrentDeviceQuery(
                            meterDeviceId, meterActiveVersionId, List.of("voltage"))),
                    dispatcher,
                    null,
                    Duration.ofSeconds(60),
                    env.appMqttBrokerOverride());
            ticketClient.start();

            // 真实设备发送带唯一高精度电压值的上报，验证实时票据通道 15 秒内实收并精准还原 BigDecimal
            liveDevice.reportProperties(Map.of("voltage", probeVoltage))
                    .awaitPersisted(Duration.ofSeconds(15));
            assertThat(receivedLatch.await(15, TimeUnit.SECONDS))
                    .as("实时票据通道 %s 应在 15 秒内收到电压值 %s 的真实属性事件帧", expectedChannel, probeVoltage)
                    .isTrue();
            ThingsLinkInboundEvent.PropertyReportMessage actual = receivedEvent.get();
            assertThat(actual).isNotNull();
            assertThat(actual.channel()).isEqualTo(expectedChannel);
            assertThat(actual.deviceId()).isEqualTo(meterDeviceId);
            assertThat(actual.decimalValue("voltage")).isEqualTo(probeVoltage);
            return true;
        } catch (ThingsLinkApiException apiError) {
            scanner.assertThrowableRedacted("realtimeTicket-" + protocol.name(), apiError);
            if (apiError.httpStatus() == 503 || apiError.errorCode() == ThingsLinkErrorCodes.INTEGRATION_NOT_ENABLED) {
                return false;
            }
            throw apiError;
        } finally {
            closeQuietly(ticketClient);
        }
    }

    private void assumePrimaryConfigured() {
        Assumptions.assumeTrue(env.isPrimaryConfigured(), env.missingPrimaryReason());
    }

    private static <T> T pollUntil(Duration timeout, Supplier<Optional<T>> supplier) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            Optional<T> found = supplier.get();
            if (found.isPresent()) {
                return found.get();
            }
            Thread.sleep(250);
        }
        return supplier.get().orElseThrow(() -> new AssertionError("等待远端异步投影超时（" + timeout + "）"));
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
    }
}
