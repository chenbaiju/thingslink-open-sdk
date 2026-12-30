# ThingsLink Open SDK (`io.thingslink`)

[English](README.md) | 简体中文

面向 **`thingslink.io` 云平台（SaaS）** 的官方开源 Java 21 / Spring Boot 4 二次开发套件（Apache-2.0，Maven 坐标 `io.thingslink:thingslink-open-sdk-*`，独立仓库：[https://github.com/thingslinkio/thingslink-open-sdk](https://github.com/thingslinkio/thingslink-open-sdk)）。

## 核心特性

- **面向 `thingslink.io` 公网 SaaS**：账号在 `thingslink.io` 注册并签发项目 `X-Api-Key`，全程严格执行平台 4 档订阅套餐与预充值按量付费（PAYG）额度，不含任何自部署买断或离线签名授权逻辑。
- **零服务端内核与零数据库表原型边界**：所有公开制品仅包含公开协议（HTTPS OpenAPI / MQTT 3.1.1 over TLS & WSS / WebSocket / 5 头 HMAC-SHA256 Webhook 验签），通过构建期 Enforcer 门禁与洁净守卫脚本保障零内部服务端依赖、零 `.sql` 资源文件。
- **代码化建模与设备建档**：声明式 `ThingModelSpec` 一键同步设备类型、属性/事件/命令并发布不可变版本，内置幂等设备建档、连接凭据读取以及动态注册/取证能力。
- **双通道快速接收设备上报**：
  - **App MQTT（默认主推）**：零公网回调域名即可接收 `ATTRIBUTES`、`EVENT`、`COMMAND_REPLY`、`DATA`、`ALARM`、`ONLINE` 全部 6 大消息族，另内置短期实时票据（`WS` / `MQTT`）自动续签与守护线程指数退避重连；
  - **生产级 HMAC-SHA256 Webhook Inbox Starter**：5 头验签、±300s 防重放与 Nonce 拦截、双密钥轮换及 `(subscription_scope, event_id)` 事务幂等去重。
- **设备侧 MQTT 3.1.1 客户端与存量协议桥接**：内置 `thingslink-open-sdk-device-mqtt`（一机一密 / 一型一密动态注册 / `Project-Key` 动态取证 / UUIDv7 / `PERSISTED` 两阶段回执确认与补查 / 下行命令与属性设置去重回复 / 运行日志与认证授时）以及 `thingslink-protocol-bridge`（双维度速率整形防打爆按量钱包、本地磁盘队列与 TCP/HTTP 协议适配）。

## 5 分钟快速接入指南

### 步骤 1：在 `thingslink.io` 签发项目 `X-Api-Key`

1. 登录 [https://thingslink.io](https://thingslink.io)，进入目标项目后打开 **「设置 → API Key」** 签发项目 `X-Api-Key`（密钥仅签发时展示一次，请通过环境变量或密钥管理系统注入，切勿硬编码进代码仓库）。
2. **订阅套餐与按量计费边界**：`FREE` 档位不包含开放 API 能力；请确保项目处于包含开放 API 商业能力的付费订阅档位或具备有效按量付费（PAYG）额度。SDK 严格透传服务端限流、套餐上限与按量钱包停服裁决（`ThingsLinkQuotaExceededException`）。
3. **最小权限 Scope 建议**：按实际业务按需勾选最小集合，例如：
   - 声明式建模与发布：`model:read`、`model:write`
   - 设备建档、当前值与历史查询：`device:read`、`device:write`
   - 远程控制与期望属性下发：`device:control`
   - 读取设备连接参数或签发产品凭据：`credential:read`
   - App MQTT / 实时票据订阅：`realtime:subscribe`（事件历史与告警查询按需增配 `event:read`、`alarm:read`）

### 步骤 2：引入依赖（Maven / Gradle）

`1.0.0` 已正式发布至 [Maven Central](https://central.sonatype.com/artifact/io.thingslink/thingslink-open-sdk-bom/1.0.0)，无需配置额外私服仓库即可直接拉取。

#### Maven

```xml
<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-bom</artifactId>
            <version>1.0.0</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <!-- 业务端一站式 Starter（含 OpenAPI 客户端、App MQTT 接收与注解驱动监听） -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-spring-boot-starter</artifactId>
    </dependency>

    <!-- 可选：设备/网关/模拟器侧 MQTT 3.1.1 TLS/WSS 直连客户端 -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-device-mqtt</artifactId>
    </dependency>

    <!-- 可选：生产级 5 头 HMAC-SHA256 Webhook 接收与事务幂等 Inbox Starter -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-webhook-starter</artifactId>
    </dependency>
</dependencies>
```

#### Gradle（Kotlin DSL）

```kotlin
dependencies {
    implementation(platform("io.thingslink:thingslink-open-sdk-bom:1.0.0"))

    // 业务端一站式 Starter
    implementation("io.thingslink:thingslink-open-sdk-spring-boot-starter")

    // 可选：设备侧 MQTT 3.1.1 TLS/WSS 直连客户端
    implementation("io.thingslink:thingslink-open-sdk-device-mqtt")

    // 可选：生产级 HMAC-SHA256 Webhook Inbox Starter
    implementation("io.thingslink:thingslink-open-sdk-webhook-starter")
}
```

### 步骤 3：`application.yml` 最小配置

```yaml
thingslink:
  api-key: ${THINGSLINK_API_KEY}
  receiver:
    app-mqtt:
      enabled: true
```

### 步骤 4：代码化建模、建设备、秒收上报与设备侧 MQTTS 接入

#### 业务端服务示例（Spring Boot）

```java
import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.client.ModelClient;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.openapi.command.OpenCommandDtos;
import io.thingslink.sdk.openapi.device.OpenDeviceDtos;
import io.thingslink.sdk.openapi.model.EventLevel;
import io.thingslink.sdk.openapi.model.NetworkType;
import io.thingslink.sdk.starter.annotation.ThingsLinkPropertyListener;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;

@Service
public class SmartMeterService {

    private final ThingsLinkClient client;

    public SmartMeterService(ThingsLinkClient client) {
        this.client = client;
    }

    // 1. 声明式建模、幂等发布并创建设备获取 MQTT 凭据
    public OpenDeviceDtos.DeviceConnectionAccess onboardMeter(String serialNo) {
        ThingModelSpec spec = ThingModelSpec.builder("smart_meter_v1", "智能电表")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .reportNumberProperty("voltage", "相电压", "V", 2, 0, 500)
                .event("overload", "过载报警", EventLevel.WARNING, p -> p.requiredNumber("current", "电流"))
                .command("switchRelay", "远程拉合闸",
                        "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
                        10)
                .build();

        ModelClient.SyncedDeviceType synced = client.models().syncAndPublish(spec);
        OpenDeviceDtos.DeviceRecord device = client.devices().create(
                "create-meter:" + serialNo, synced.deviceTypeId(), serialNo, "电表-" + serialNo);
        return client.devices().getConnectionAccess(device.id());
    }

    // 2. 零公网回调域名秒收 App MQTT（亦无缝兼容 Webhook）属性上报
    @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
    public void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage message) {
        BigDecimal voltage = message.decimalValue("voltage");
        // 按高精度 BigDecimal 处理设备遥测
    }

    // 3. 幂等下发下行控制命令（遇超时自动经 /commands/by-key 恢复受理事实）
    public OpenCommandDtos.CommandResult switchRelay(UUID deviceId, String orderId, boolean turnOn) {
        return client.commands().submitAndRecover(
                deviceId, "relay:" + orderId, "switchRelay", Map.of("on", turnOn));
    }
}
```

#### 设备侧 MQTTS 快速接入示例（`thingslink-open-sdk-device-mqtt`）

```java
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.device.UplinkReceipt;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Map;

try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
        .brokerUri("mqtts://api.thingslink.io:8883")
        .projectKey(projectKey)
        .projectSecret(connectionAccess.projectKey())
        .deviceKey(deviceKey)
        .accessToken(connectionAccess.accessToken())
        .modelVersion("1.0.0")
        .onCommand("switchRelay", ctx -> {
            ctx.replyAck();
            ctx.replySuccess(Map.of("ok", true));
        })
        .build()) {
    device.connectAndAwaitReady(Duration.ofSeconds(10));
    UplinkReceipt receipt = device.reportProperties(Map.of("voltage", new BigDecimal("220.50")))
            .awaitPersisted(Duration.ofSeconds(15));
}
```

## 模块结构

| Maven Artifact | 说明 |
| --- | --- |
| `thingslink-open-sdk-bom` | 统一依赖版本管理 BOM |
| `thingslink-open-sdk-openapi` | `/api/open/v1/**` 与设备动态注册公开不可变 DTO 与高精度 JSON 编解码 |
| `thingslink-open-sdk-core` | 纯 Java 21 核心客户端（OpenAPI、物模型声明同步、命令幂等恢复、HMAC 验签与统一事件模型） |
| `thingslink-open-sdk-mqtt-receiver` | 业务端实时接收客户端（App MQTT 6 大消息族 + 实时票据 MQTT/WS + 断线补拉回调） |
| `thingslink-open-sdk-webhook-starter` | Spring Boot 4 生产级 Webhook 接收与事务幂等 Inbox Starter |
| `thingslink-open-sdk-spring-boot-starter` | 一站式业务端 Starter（自动装配客户端、双通道接收与 `@ThingsLink*Listener` 注解驱动） |
| `thingslink-open-sdk-device-mqtt` | 设备/网关/模拟器 MQTT 3.1.1 TLS/WSS 直连客户端 |
| `thingslink-protocol-bridge` | 存量非标设备协议桥接框架（`thingslink-bridge-spi`、`thingslink-bridge-core`、`thingslink-bridge-connectors`） |
| `examples` | 端到端演示工程（建模 → 设备上报 → 实时监听 → 指令下发） |

## 本地构建与洁净验证

### 1. 默认构建与快速单元测试（零 Docker / 零外网依赖）

```bash
./mvnw clean verify
```

### 2. 真实中间件容器集成测试（EMQX + PostgreSQL，需本机 Docker）

```bash
./mvnw -Pcontainer-it verify
```

支持通过环境变量 `THINGSLINK_IT_EMQX_IMAGE` 与 `THINGSLINK_IT_POSTGRES_IMAGE` 覆盖容器镜像坐标。

### 3. 真后端黑盒端到端联调（`e2e-live` Profile）

仅在显式激活 `-Pe2e-live` 且配置环境变量时执行；未配置必填环境变量时通过 JUnit 5 Assumptions 自动优雅跳过。

```bash
THINGSLINK_E2E_BASE_URL=https://api.thingslink.io \
THINGSLINK_E2E_API_KEY=<your-paid-project-api-key> \
THINGSLINK_E2E_PROJECT_KEY=<your-project-protocol-key> \
./mvnw -Pe2e-live verify
```

可选环境变量（完整模板见 `examples/e2e-live.env.example`，可直接复制填写后 `source` 加载，用于本地回环联调、动态取证、商业门控、子集 Key 与跨项目隔离验收）：
- `THINGSLINK_E2E_ALLOW_INSECURE_LOOPBACK=true` / `THINGSLINK_E2E_ALLOW_PLAIN_MQTT=true`（仅本地回环测试使用）
- `THINGSLINK_E2E_MQTT_BROKER_OVERRIDE` / `THINGSLINK_E2E_APP_MQTT_BROKER_OVERRIDE`
- `THINGSLINK_E2E_PROJECT_KEY_SECRET`（动态取证 `POST /device/v1/certificate` 请求头，省略时复用连接参数密钥）
- `THINGSLINK_E2E_PRODUCT_IDENTIFIER`（已授权产品识别码，用于实测 `registerByProductIdentifier`）
- `THINGSLINK_E2E_FREE_API_KEY`（FREE 档 `403 / 50062` 实测）
- `THINGSLINK_E2E_PAUSED_API_KEY`（按量停服 `409 / 50067` 实测）
- `THINGSLINK_E2E_SUBSET_API_KEY`、`THINGSLINK_E2E_SUBSET_ALLOWED_DEVICE_ID`、`THINGSLINK_E2E_SUBSET_OUTSIDE_DEVICE_ID`（子集白名单内正向可读与越界 `403 / 80004` 实测）
- `THINGSLINK_E2E_QUOTA_FULL_API_KEY`（设备配额满额 `429 / 30035` 实测）
- `THINGSLINK_E2E_OTHER_PROJECT_API_KEY`（另一项目 Key 跨项目零可见性隔离实测）

### 4. 发布制品洁净守卫与外部空白工程独立消费冒烟

```bash
python3 -B scripts/verify-clean-artifacts.py
python3 -B scripts/verify-external-consumer-smoke.py
```

其中 `scripts/verify-external-consumer-smoke.py` 会自动在系统临时目录中依次验证两类独立空白工程：
1. **空白 Spring Boot 4.1.0 工程**（引入 `spring-boot-starter`、`webhook-starter`、`device-mqtt`）；
2. **纯 Java 21（零 Spring）工程**（仅导入 `thingslink-open-sdk-bom`，验证 `core`、`device-mqtt`、`mqtt-receiver`、`bridge-connectors` 在零 `org.springframework` 依赖下完整运行通过）。

## 开源协议与链接

- 开源协议：[Apache License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0)
- 官方平台：[https://thingslink.io](https://thingslink.io)
- Maven Central：[io.thingslink:thingslink-open-sdk-bom](https://central.sonatype.com/artifact/io.thingslink/thingslink-open-sdk-bom/1.0.0)
- GitHub 仓库：[https://github.com/thingslinkio/thingslink-open-sdk](https://github.com/thingslinkio/thingslink-open-sdk)
