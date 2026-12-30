# ThingsLink Open SDK (`io.thingslink`)

English | [简体中文](README.zh-CN.md)

Official open-source Java 21 / Spring Boot 4 SDK for **`thingslink.io` Cloud (SaaS)** (Apache-2.0, Maven coordinates `io.thingslink:thingslink-open-sdk-*`, repository: [https://github.com/thingslinkio/thingslink-open-sdk](https://github.com/thingslinkio/thingslink-open-sdk)).

## Core Capabilities

- **Built Exclusively for `thingslink.io` Cloud SaaS**: Accounts register on `thingslink.io` and authenticate via project `X-Api-Key`. All operations strictly enforce the platform's 4-tier subscription plans and prepaid pay-as-you-go (PAYG) quotas server-side, with zero self-hosted buy-out or offline signed license logic.
- **Zero Server Core & Zero SQL Schema Boundary**: Public artifacts contain only public protocols (HTTPS OpenAPI, MQTT 3.1.1 over TLS/WSS, WebSocket, and 5-header HMAC-SHA256 Webhook verification). Build-time enforcer rules and artifact hygiene scripts guarantee zero internal server dependencies and zero `.sql` schema files.
- **Declarative Thing Modeling & Device Provisioning**: `ThingModelSpec` synchronizes device types, properties, events, and commands and publishes immutable versions in code; idempotent device creation, connection credential retrieval, and dynamic registration/certificate issuance are built in.
- **Dual-Channel Real-Time Event Reception**:
  - **App MQTT (Recommended Default)**: Receive all 6 `ProjectMqttView` families (`ATTRIBUTES`, `EVENT`, `COMMAND_REPLY`, `DATA`, `ALARM`, `ONLINE`) without exposing a public callback domain; also includes short-lived Realtime Tickets (`WS` / `MQTT`) with automatic renewal and daemon-thread exponential backoff reconnect.
  - **Production HMAC-SHA256 Webhook Inbox Starter**: 5-header signature verification, ±300s replay protection with nonce tracking, dual-key rotation, and transactional `(subscription_scope, event_id)` idempotency.
- **Device-Side MQTT 3.1.1 Client & Protocol Bridge**: `thingslink-open-sdk-device-mqtt` (per-device / per-product dynamic registration, `Project-Key` dynamic certificate, UUIDv7, `PERSISTED` two-phase delivery receipts & receipt query, deduplicated downlink command/property-set handling, runtime logs, and authenticated time sync) and `thingslink-protocol-bridge` (dual-dimension rate shaping to protect PAYG wallets, disk spill queue, and TCP/HTTP protocol adapters).

## 5-Minute Quick Start

### Step 1: Issue a Project `X-Api-Key` on `thingslink.io`

1. Sign in to [https://thingslink.io](https://thingslink.io), open your target project, and navigate to **Settings → API Keys** to issue a project `X-Api-Key` (the secret is shown only once—inject it via environment variables or a secret manager rather than committing it to source control).
2. **Subscription Plan & PAYG Quotas**: The `FREE` tier does not include Open API access. Ensure your project is on a paid plan with Open API capability enabled or has active PAYG quota. The SDK surfaces server-side rate limits, plan limits, and PAYG pause states faithfully via `ThingsLinkQuotaExceededException`.
3. **Least-Privilege Scope Recommendations**:
   - Declarative modeling & publishing: `model:read`, `model:write`
   - Device onboarding, current values & history queries: `device:read`, `device:write`
   - Downlink commands & desired property updates: `device:control`
   - Device connection credentials or product credentials: `credential:read`
   - App MQTT / Realtime Ticket subscriptions: `realtime:subscribe` (add `event:read`, `alarm:read` as needed)

### Step 2: Add Dependencies (Maven / Gradle)

`1.0.0` is published on [Maven Central](https://central.sonatype.com/artifact/io.thingslink/thingslink-open-sdk-bom/1.0.0) and can be resolved directly without extra repository configuration.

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
    <!-- All-in-one Spring Boot Starter (OpenAPI client, App MQTT receiver & annotation listeners) -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-spring-boot-starter</artifactId>
    </dependency>

    <!-- Optional: Device / gateway / simulator MQTT 3.1.1 TLS/WSS client -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-device-mqtt</artifactId>
    </dependency>

    <!-- Optional: Production 5-header HMAC-SHA256 Webhook receiver & transactional Inbox Starter -->
    <dependency>
        <groupId>io.thingslink</groupId>
        <artifactId>thingslink-open-sdk-webhook-starter</artifactId>
    </dependency>
</dependencies>
```

#### Gradle (Kotlin DSL)

```kotlin
dependencies {
    implementation(platform("io.thingslink:thingslink-open-sdk-bom:1.0.0"))

    // All-in-one Spring Boot Starter
    implementation("io.thingslink:thingslink-open-sdk-spring-boot-starter")

    // Optional: Device-side MQTT 3.1.1 TLS/WSS client
    implementation("io.thingslink:thingslink-open-sdk-device-mqtt")

    // Optional: Production HMAC-SHA256 Webhook Inbox Starter
    implementation("io.thingslink:thingslink-open-sdk-webhook-starter")
}
```

### Step 3: Minimal `application.yml`

```yaml
thingslink:
  api-key: ${THINGSLINK_API_KEY}
  receiver:
    app-mqtt:
      enabled: true
```

### Step 4: Model, Onboard, Listen & Control Devices in Code

#### Northbound Business Service (Spring Boot)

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

    // 1. Declaratively define and publish a Thing Model, create a device, and fetch MQTT credentials
    public OpenDeviceDtos.DeviceConnectionAccess onboardMeter(String serialNo) {
        ThingModelSpec spec = ThingModelSpec.builder("smart_meter_v1", "Smart Meter")
                .directDevice()
                .networkType(NetworkType.CELLULAR_4G)
                .reportNumberProperty("voltage", "Phase Voltage", "V", 2, 0, 500)
                .event("overload", "Overload Alarm", EventLevel.WARNING, p -> p.requiredNumber("current", "Current"))
                .command("switchRelay", "Switch Relay",
                        "{\"type\":\"object\",\"properties\":{\"on\":{\"type\":\"boolean\"}},\"required\":[\"on\"],\"additionalProperties\":false}",
                        10)
                .build();

        ModelClient.SyncedDeviceType synced = client.models().syncAndPublish(spec);
        OpenDeviceDtos.DeviceRecord device = client.devices().create(
                "create-meter:" + serialNo, synced.deviceTypeId(), serialNo, "Meter-" + serialNo);
        return client.devices().getConnectionAccess(device.id());
    }

    // 2. Receive real-time telemetry over App MQTT (and Webhook seamlessly) with zero public callback domain
    @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
    public void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage message) {
        BigDecimal voltage = message.decimalValue("voltage");
        // Process high-precision BigDecimal telemetry
    }

    // 3. Submit idempotent downlink commands (recovers accepted state via /commands/by-key on timeout)
    public OpenCommandDtos.CommandResult switchRelay(UUID deviceId, String orderId, boolean turnOn) {
        return client.commands().submitAndRecover(
                deviceId, "relay:" + orderId, "switchRelay", Map.of("on", turnOn));
    }
}
```

#### Device-Side MQTTS Quick Start (`thingslink-open-sdk-device-mqtt`)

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

## Module Matrix

| Maven Artifact | Description |
| --- | --- |
| `thingslink-open-sdk-bom` | Unified Bill of Materials (BOM) for all SDK modules |
| `thingslink-open-sdk-openapi` | Immutable public DTOs & high-precision JSON codecs for `/api/open/v1/**` and device provisioning |
| `thingslink-open-sdk-core` | Pure Java 21 core client (OpenAPI, `ThingModelSpec`, idempotent command recovery, HMAC verification, unified events) |
| `thingslink-open-sdk-mqtt-receiver` | Real-time receiver clients (App MQTT 6 families + Realtime Ticket MQTT/WS + reconnect resync callback) |
| `thingslink-open-sdk-webhook-starter` | Production Spring Boot 4 Webhook controller, replay guard & transactional idempotent Inbox Starter |
| `thingslink-open-sdk-spring-boot-starter` | All-in-one Spring Boot 4 Starter (auto-configuration, dual-channel reception & `@ThingsLink*Listener` annotations) |
| `thingslink-open-sdk-device-mqtt` | Device / gateway / simulator MQTT 3.1.1 TLS/WSS client with `PERSISTED` receipt tracking & command deduplication |
| `thingslink-protocol-bridge` | Legacy / custom protocol bridge framework (`thingslink-bridge-spi`, `thingslink-bridge-core`, `thingslink-bridge-connectors`) |
| `examples` | End-to-end sample project (modeling → device telemetry → real-time listeners → downlink commands) |

## Local Build & Verification

### 1. Default Build & Fast Unit Tests (Zero Docker / Zero Network)

```bash
./mvnw clean verify
```

### 2. Real Middleware Container Integration Tests (EMQX + PostgreSQL, Requires Docker)

```bash
./mvnw -Pcontainer-it verify
```

Override container images if needed via `THINGSLINK_IT_EMQX_IMAGE` and `THINGSLINK_IT_POSTGRES_IMAGE`.

### 3. Live SaaS Black-Box E2E Suite (`e2e-live` Profile)

Runs only when `-Pe2e-live` is explicitly enabled and required environment variables are set; skipped cleanly via JUnit 5 Assumptions otherwise.

```bash
THINGSLINK_E2E_BASE_URL=https://api.thingslink.io \
THINGSLINK_E2E_API_KEY=<your-paid-project-api-key> \
THINGSLINK_E2E_PROJECT_KEY=<your-project-protocol-key> \
./mvnw -Pe2e-live verify
```

Optional environment variables (complete template in `examples/e2e-live.env.example`):
- `THINGSLINK_E2E_ALLOW_INSECURE_LOOPBACK=true` / `THINGSLINK_E2E_ALLOW_PLAIN_MQTT=true` (local loopback testing only)
- `THINGSLINK_E2E_MQTT_BROKER_OVERRIDE` / `THINGSLINK_E2E_APP_MQTT_BROKER_OVERRIDE`
- `THINGSLINK_E2E_PROJECT_KEY_SECRET` (header secret for `POST /device/v1/certificate`; defaults to connection access key)
- `THINGSLINK_E2E_PRODUCT_IDENTIFIER` (authorized product identifier for `registerByProductIdentifier`)
- `THINGSLINK_E2E_FREE_API_KEY` (`FREE` plan `403 / 50062` verification)
- `THINGSLINK_E2E_PAUSED_API_KEY` (PAYG paused `409 / 50067` verification)
- `THINGSLINK_E2E_SUBSET_API_KEY`, `THINGSLINK_E2E_SUBSET_ALLOWED_DEVICE_ID`, `THINGSLINK_E2E_SUBSET_OUTSIDE_DEVICE_ID` (device-subset allowlist positive & `403 / 80004` negative verification)
- `THINGSLINK_E2E_QUOTA_FULL_API_KEY` (device quota hard cap `429 / 30035` zero-retry verification)
- `THINGSLINK_E2E_OTHER_PROJECT_API_KEY` (cross-project zero-visibility isolation verification)

### 4. Artifact Hygiene Guard & External Consumer Smoke Tests

```bash
python3 -B scripts/verify-clean-artifacts.py
python3 -B scripts/verify-external-consumer-smoke.py
```

`scripts/verify-external-consumer-smoke.py` verifies two isolated blank projects in a temporary directory:
1. **Blank Spring Boot 4.1.0 project** (`spring-boot-starter`, `webhook-starter`, `device-mqtt`);
2. **Pure Java 21 (Zero Spring) project** importing `thingslink-open-sdk-bom` (`core`, `device-mqtt`, `mqtt-receiver`, `bridge-connectors` with zero `org.springframework` dependencies).

## License & Links

- License: [Apache License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0)
- Platform: [https://thingslink.io](https://thingslink.io)
- Maven Central: [io.thingslink:thingslink-open-sdk-bom](https://central.sonatype.com/artifact/io.thingslink/thingslink-open-sdk-bom/1.0.0)
- GitHub Repository: [https://github.com/thingslinkio/thingslink-open-sdk](https://github.com/thingslinkio/thingslink-open-sdk)
