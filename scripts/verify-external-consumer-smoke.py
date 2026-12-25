#!/usr/bin/env python3
"""
ThingsLink Open SDK 外部空白工程双场景独立消费冒烟验证脚本。

验证流程：
1. 在 thingslink-open-sdk/ 执行 ./mvnw install -DskipTests -q，将当前版本 SDK 制品安装至本地 Maven 仓库；
2. 场景 A（空白 Spring Boot 4.1.0 工程）：无 ThingsLink 父 POM，仅 import spring-boot-dependencies:4.1.0 与
   io.thingslink:thingslink-open-sdk-bom，引入 spring-boot-starter、webhook-starter、device-mqtt，
   校验 dependency:tree 零 com.things.link / testcontainers / postgresql 泄漏并跑通 Spring Boot 冒烟测试；
3. 场景 B（纯 Java 21 零 Spring 工程）：不引入 spring-boot-dependencies，仅 import thingslink-open-sdk-bom，
   引入 core、device-mqtt、mqtt-receiver、bridge-connectors，校验 dependency:tree 绝不含
   com.things.link、org.springframework、org.testcontainers、org.postgresql，并跑通纯 Java 21 冒烟测试；
4. 自动清理全部系统临时目录并输出双场景通过标记。
"""

from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET


SPRING_BOOT_POM_TEMPLATE = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>external-thingslink-consumer-smoke</artifactId>
    <version>0.0.1-SNAPSHOT</version>
    <packaging>jar</packaging>

    <properties>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <java.version>21</java.version>
        <maven.compiler.release>21</maven.compiler.release>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>org.springframework.boot</groupId>
                <artifactId>spring-boot-dependencies</artifactId>
                <version>4.1.0</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
            <dependency>
                <groupId>io.thingslink</groupId>
                <artifactId>thingslink-open-sdk-bom</artifactId>
                <version>{sdk_version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-spring-boot-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-webhook-starter</artifactId>
        </dependency>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-device-mqtt</artifactId>
        </dependency>
        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-test</artifactId>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.15.0</version>
                <configuration>
                    <release>21</release>
                    <parameters>true</parameters>
                </configuration>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.5.6</version>
                <configuration>
                    <trimStackTrace>false</trimStackTrace>
                </configuration>
            </plugin>
        </plugins>
    </build>
</project>
"""

SPRING_APP_JAVA = """package com.example.consumer;

import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ExternalConsumerApplication {
}
"""

SPRING_LISTENER_JAVA = """package com.example.consumer;

import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.starter.annotation.ThingsLinkPropertyListener;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Component
public class MeterPropertyConsumer {

    private final List<BigDecimal> receivedVoltages = new CopyOnWriteArrayList<>();

    @ThingsLinkPropertyListener(propertyKeys = {"voltage"})
    public void onVoltage(ThingsLinkInboundEvent.PropertyReportMessage message) {
        BigDecimal value = message.decimalValue("voltage");
        if (value != null) {
            receivedVoltages.add(value);
        }
    }

    public List<BigDecimal> receivedVoltages() {
        return List.copyOf(receivedVoltages);
    }
}
"""

SPRING_SMOKE_TEST_JAVA = """package com.example.consumer;

import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.openapi.json.ThingsLinkJson;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(
        classes = ExternalConsumerApplication.class,
        properties = {"thingslink.api-key=tl_smoke_test_key"})
class ExternalConsumerSmokeTest {

    @Autowired
    private ThingsLinkClient client;

    @Autowired
    private ThingsLinkEventDispatcher dispatcher;

    @Autowired
    private MeterPropertyConsumer consumer;

    @Test
    void bootstrapsSpringContextAndBuildsSdkComponentsCleanly() {
        assertThat(client).isNotNull();
        assertThat(dispatcher).isNotNull();

        dispatcher.dispatch(new ThingsLinkInboundEvent.PropertyReportMessage(
                ThingsLinkInboundEvent.EventChannel.APP_MQTT,
                UUID.randomUUID(),
                "Smoke-Meter",
                Instant.now(),
                Map.of("voltage", ThingsLinkJson.readTree("220.50"))));

        assertThat(consumer.receivedVoltages()).containsExactly(new BigDecimal("220.50"));

        ThingModelSpec spec = ThingModelSpec.builder("smoke_meter", "冒烟电表")
                .reportNumberProperty("voltage", "电压", "V", 2, 0, 500)
                .build();
        assertThat(spec.toModelSnapshot().path("properties").has("voltage")).isTrue();

        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj_smoke")
                .deviceKey("dev_smoke")
                .accessToken("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .modelVersion("1.0.0")
                .build()) {
            assertThat(device.topics().upPropertyReport())
                    .isEqualTo("tc/v1/proj_smoke/dev_smoke/up/property/report");
        }
    }
}
"""

PURE_JAVA_POM_TEMPLATE = """<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0"
         xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"
         xsi:schemaLocation="http://maven.apache.org/POM/4.0.0 https://maven.apache.org/xsd/maven-4.0.0.xsd">
    <modelVersion>4.0.0</modelVersion>

    <groupId>com.example</groupId>
    <artifactId>external-thingslink-pure-java-smoke</artifactId>
    <version>0.0.1-SNAPSHOT</version>
    <packaging>jar</packaging>

    <properties>
        <project.build.sourceEncoding>UTF-8</project.build.sourceEncoding>
        <java.version>21</java.version>
        <maven.compiler.release>21</maven.compiler.release>
    </properties>

    <dependencyManagement>
        <dependencies>
            <dependency>
                <groupId>io.thingslink</groupId>
                <artifactId>thingslink-open-sdk-bom</artifactId>
                <version>{sdk_version}</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>
        </dependencies>
    </dependencyManagement>

    <dependencies>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-core</artifactId>
        </dependency>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-device-mqtt</artifactId>
        </dependency>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-open-sdk-mqtt-receiver</artifactId>
        </dependency>
        <dependency>
            <groupId>io.thingslink</groupId>
            <artifactId>thingslink-bridge-connectors</artifactId>
        </dependency>
        <dependency>
            <groupId>org.junit.jupiter</groupId>
            <artifactId>junit-jupiter</artifactId>
            <version>5.10.5</version>
            <scope>test</scope>
        </dependency>
        <dependency>
            <groupId>org.assertj</groupId>
            <artifactId>assertj-core</artifactId>
            <version>3.27.7</version>
            <scope>test</scope>
        </dependency>
    </dependencies>

    <build>
        <plugins>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-compiler-plugin</artifactId>
                <version>3.15.0</version>
                <configuration>
                    <release>21</release>
                    <parameters>true</parameters>
                </configuration>
            </plugin>
            <plugin>
                <groupId>org.apache.maven.plugins</groupId>
                <artifactId>maven-surefire-plugin</artifactId>
                <version>3.5.6</version>
                <configuration>
                    <trimStackTrace>false</trimStackTrace>
                </configuration>
            </plugin>
        </plugins>
    </build>
</project>
"""

PURE_JAVA_SMOKE_TEST_JAVA = """package com.example.purejava;

import io.thingslink.sdk.bridge.core.DualDimensionRateLimiter;
import io.thingslink.sdk.core.ThingsLinkClient;
import io.thingslink.sdk.core.config.ThingsLinkClientConfig;
import io.thingslink.sdk.core.event.ThingsLinkEventDispatcher;
import io.thingslink.sdk.core.model.ThingModelSpec;
import io.thingslink.sdk.core.webhook.WebhookSignatureVerifier;
import io.thingslink.sdk.device.ThingsLinkMqttDevice;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import io.thingslink.sdk.receiver.mqtt.AppMqttReceiverClient;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class PureJavaConsumerSmokeTest {

    @Test
    void runsCoreDeviceReceiverWebhookAndBridgeWithoutSpringClasspath() {
        // 1. 纯 Java 21 北向客户端与声明式物模型快照
        try (ThingsLinkClient client = ThingsLinkClient.create(ThingsLinkClientConfig.builder()
                .apiKey("tl_pure_java_smoke_key")
                .build())) {
            assertThat(client.config().baseUri().toString()).isEqualTo("https://api.thingslink.io");
        }

        ThingModelSpec spec = ThingModelSpec.builder("pure_java_meter", "纯Java电表")
                .reportNumberProperty("voltage", "电压", "V", 2, 0, 500)
                .build();
        assertThat(spec.toModelSnapshot().path("properties").has("voltage")).isTrue();

        // 2. 设备侧 MQTT 客户端构造
        try (ThingsLinkMqttDevice device = ThingsLinkMqttDevice.builder()
                .projectKey("proj_pure")
                .deviceKey("dev_pure")
                .accessToken("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef")
                .modelVersion("1.0.0")
                .build()) {
            assertThat(device.topics().upPropertyReport())
                    .isEqualTo("tc/v1/proj_pure/dev_pure/up/property/report");
        }

        // 3. App MQTT 接收客户端构造
        UUID viewKey = UuidV7Generator.generate();
        try (AppMqttReceiverClient receiver = AppMqttReceiverClient.builder()
                .brokerUri("ssl://mqtt-app.thingslink.io:8883")
                .viewKey(viewKey)
                .password("view_secret_pure")
                .dispatcher(new ThingsLinkEventDispatcher())
                .build()) {
            assertThat(receiver.topicFilters()).containsExactly("tl-view-v1:" + viewKey + "/#");
        }

        // 4. 独立 5 头 HMAC-SHA256 Webhook 签名与验签
        Instant fixedNow = Instant.parse("2026-12-24T12:00:00Z");
        Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
        byte[] secret = "pure_java_webhook_secret_key_32b".getBytes(StandardCharsets.UTF_8);
        UUID deliveryId = UuidV7Generator.generate();
        UUID eventId = UuidV7Generator.generate();
        UUID deviceId = UuidV7Generator.generate();
        long ts = fixedNow.getEpochSecond();
        String nonce = "nonce-pure-java-1";
        byte[] rawBody = ("{\\"deliveryId\\":\\"" + deliveryId + "\\",\\"event\\":{\\"eventId\\":\\"" + eventId
                + "\\",\\"eventType\\":\\"device.online\\",\\"schemaVersion\\":1,\\"deviceId\\":\\"" + deviceId
                + "\\",\\"payload\\":{}}}").getBytes(StandardCharsets.UTF_8);
        String sig = WebhookSignatureVerifier.sign(secret, ts, nonce, deliveryId, rawBody);

        try (WebhookSignatureVerifier verifier = WebhookSignatureVerifier.ofKeys(
                "key-1", secret, null, null, 300L, fixedClock)) {
            WebhookSignatureVerifier.VerificationResult verified = verifier.verify(Map.of(
                    WebhookSignatureVerifier.HEADER_DELIVERY_ID, List.of(deliveryId.toString()),
                    WebhookSignatureVerifier.HEADER_TIMESTAMP, List.of(Long.toString(ts)),
                    WebhookSignatureVerifier.HEADER_NONCE, List.of(nonce),
                    WebhookSignatureVerifier.HEADER_SIGNATURE, List.of(sig),
                    WebhookSignatureVerifier.HEADER_KEY_ID, List.of("key-1")), rawBody);
            assertThat(verified.valid()).isTrue();
            assertThat(verified.delivery().eventId()).isEqualTo(eventId);
        }

        // 5. 协议桥接双维度速率整形器
        DualDimensionRateLimiter limiter = new DualDimensionRateLimiter(
                5, 20, Duration.ofSeconds(10), 2, Duration.ofSeconds(30), fixedClock);
        assertThat(limiter.tryAcquire("legacy_dev_01", 3))
                .isEqualTo(DualDimensionRateLimiter.Decision.ALLOWED);
    }
}
"""


def read_sdk_version(sdk_root: Path) -> str:
    """从 BOM POM 解析当前 Open SDK 版本号。"""
    bom_pom = sdk_root / "thingslink-open-sdk-bom" / "pom.xml"
    tree = ET.parse(bom_pom)
    root = tree.getroot()
    ns = {"m": "http://maven.apache.org/POM/4.0.0"}
    version = root.findtext("m:version", namespaces=ns)
    if not version:
        raise RuntimeError(f"无法从 {bom_pom} 解析版本号")
    return version.strip()


def run_cmd(cmd: list[str], cwd: Path, label: str) -> str:
    """执行子进程命令并在失败时输出完整诊断信息。"""
    proc = subprocess.run(
        cmd,
        cwd=str(cwd),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        text=True,
    )
    if proc.returncode != 0:
        print(f"[FAIL] {label} 执行失败（exit={proc.returncode}）:\n{proc.stdout}", file=sys.stderr)
        raise SystemExit(proc.returncode)
    return proc.stdout


def assert_tree_clean(tree_output: str, forbidden_tokens: tuple[str, ...], scenario_label: str) -> None:
    """校验依赖树输出中不包含任何禁止泄漏的坐标前缀。"""
    for token in forbidden_tokens:
        if token in tree_output:
            print(
                f"[FAIL] {scenario_label}依赖树检测到禁止泄漏坐标 ({token}):\n{tree_output}",
                file=sys.stderr,
            )
            raise SystemExit(1)


def verify_spring_boot_consumer(mvn_exec: str, sdk_version: str) -> None:
    """场景 A：验证独立空白 Spring Boot 4.1.0 工程消费冒烟。"""
    with tempfile.TemporaryDirectory(prefix="thingslink-sdk-spring-smoke-") as tmp_dir:
        project_dir = Path(tmp_dir)
        (project_dir / "pom.xml").write_text(
            SPRING_BOOT_POM_TEMPLATE.format(sdk_version=sdk_version), encoding="utf-8"
        )
        main_pkg = project_dir / "src" / "main" / "java" / "com" / "example" / "consumer"
        test_pkg = project_dir / "src" / "test" / "java" / "com" / "example" / "consumer"
        main_pkg.mkdir(parents=True, exist_ok=True)
        test_pkg.mkdir(parents=True, exist_ok=True)

        (main_pkg / "ExternalConsumerApplication.java").write_text(SPRING_APP_JAVA, encoding="utf-8")
        (main_pkg / "MeterPropertyConsumer.java").write_text(SPRING_LISTENER_JAVA, encoding="utf-8")
        (test_pkg / "ExternalConsumerSmokeTest.java").write_text(SPRING_SMOKE_TEST_JAVA, encoding="utf-8")

        tree_output = run_cmd(
            [mvn_exec, "-B", "dependency:tree"],
            cwd=project_dir,
            label="Spring Boot 空白工程 dependency:tree 检查",
        )
        assert_tree_clean(
            tree_output,
            ("com.things.link", "org.testcontainers", "org.postgresql"),
            "Spring Boot 空白工程",
        )
        run_cmd(
            [mvn_exec, "-B", "clean", "test"],
            cwd=project_dir,
            label="Spring Boot 空白工程 clean test 冒烟测试",
        )


def verify_pure_java_consumer(mvn_exec: str, sdk_version: str) -> None:
    """场景 B：验证纯 Java 21（零 Spring）空白工程消费冒烟。"""
    with tempfile.TemporaryDirectory(prefix="thingslink-sdk-pure-java-smoke-") as tmp_dir:
        project_dir = Path(tmp_dir)
        (project_dir / "pom.xml").write_text(
            PURE_JAVA_POM_TEMPLATE.format(sdk_version=sdk_version), encoding="utf-8"
        )
        test_pkg = project_dir / "src" / "test" / "java" / "com" / "example" / "purejava"
        test_pkg.mkdir(parents=True, exist_ok=True)
        (test_pkg / "PureJavaConsumerSmokeTest.java").write_text(PURE_JAVA_SMOKE_TEST_JAVA, encoding="utf-8")

        tree_output = run_cmd(
            [mvn_exec, "-B", "dependency:tree"],
            cwd=project_dir,
            label="纯 Java 21 空白工程 dependency:tree 检查",
        )
        assert_tree_clean(
            tree_output,
            ("com.things.link", "org.springframework", "org.testcontainers", "org.postgresql"),
            "纯 Java 21 空白工程",
        )
        run_cmd(
            [mvn_exec, "-B", "clean", "test"],
            cwd=project_dir,
            label="纯 Java 21 空白工程 clean test 冒烟测试",
        )


def main() -> int:
    sdk_root = Path(__file__).resolve().parent.parent
    mvnw = sdk_root / "mvnw"
    if not mvnw.is_file():
        print(f"[FAIL] 未找到 Maven Wrapper: {mvnw}", file=sys.stderr)
        return 1

    sdk_version = read_sdk_version(sdk_root)
    mvn_exec = shutil.which("mvn") or str(mvnw)

    # 第一步：将当前版本 Open SDK 制品安装至本地 Maven 仓库
    run_cmd([str(mvnw), "install", "-DskipTests", "-q"], cwd=sdk_root, label="安装 Open SDK 至本地仓库")

    # 第二步：场景 A — Spring Boot 4.1.0 空白工程消费冒烟
    verify_spring_boot_consumer(mvn_exec, sdk_version)
    print(f"[PASS] 场景 A — Spring Boot 4.1.0 空白工程独立消费冒烟通过（BOM={sdk_version}）。")

    # 第三步：场景 B — 纯 Java 21（零 Spring）空白工程消费冒烟
    verify_pure_java_consumer(mvn_exec, sdk_version)
    print(f"[PASS] 场景 B — 纯 Java 21（零 Spring）空白工程独立消费冒烟通过（BOM={sdk_version}，零 org.springframework 依赖）。")

    print(
        f"[PASS] ThingsLink Open SDK 外部空白工程双场景独立消费冒烟全部通过"
        f"（Spring Boot 4.1.0 + 纯 Java 21 零 Spring，BOM={sdk_version}，零禁止依赖泄漏）。"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
