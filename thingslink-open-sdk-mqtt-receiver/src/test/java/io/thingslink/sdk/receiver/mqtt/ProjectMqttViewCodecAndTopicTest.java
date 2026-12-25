package io.thingslink.sdk.receiver.mqtt;

import io.thingslink.sdk.core.event.ThingsLinkInboundEvent;
import io.thingslink.sdk.openapi.util.UuidV7Generator;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class ProjectMqttViewCodecAndTopicTest {

    @Test
    void decodesAllSixProjectMqttViewMessageFamiliesWithExactPrecision() {
        UUID viewKey = UuidV7Generator.generate();
        UUID deviceId = UuidV7Generator.generate();
        long ts = 1766560000000L;

        // 1. ATTRIBUTES
        String attrTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ATTRIBUTES);
        byte[] attrFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"attributes\":{\"voltage\":221.50,\"relayClosed\":true}}").getBytes(StandardCharsets.UTF_8);
        var attrEvent = (ThingsLinkInboundEvent.PropertyReportMessage) ProjectMqttViewFrameDecoder.decode(attrTopic, attrFrame).orElseThrow();
        assertThat(attrEvent.deviceId()).isEqualTo(deviceId);
        assertThat(attrEvent.deviceName()).isEqualTo("Meter-A");
        assertThat(attrEvent.decimalValue("voltage")).isEqualTo(new BigDecimal("221.50"));
        assertThat(attrEvent.booleanValue("relayClosed")).isTrue();

        // 2. EVENT
        String evtTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.EVENT);
        byte[] evtFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"event\":{\"method\":\"overload\",\"id\":\"01993c89-7b21-7a31-8f90-aabbccddeeff\",\"params\":{\"current\":65.25}}}")
                .getBytes(StandardCharsets.UTF_8);
        var devEvent = (ThingsLinkInboundEvent.DeviceEventMessage) ProjectMqttViewFrameDecoder.decode(evtTopic, evtFrame).orElseThrow();
        assertThat(devEvent.eventKey()).isEqualTo("overload");
        assertThat(devEvent.decimalParam("current")).contains(new BigDecimal("65.25"));

        // 3. COMMAND_REPLY
        String cmdTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.COMMAND_REPLY);
        byte[] cmdFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"command_reply\":{\"method\":\"switchRelay\",\"id\":1000,\"params\":{\"state\":\"APPLIED\"}}}")
                .getBytes(StandardCharsets.UTF_8);
        var cmdReply = (ThingsLinkInboundEvent.CommandReplyMessage) ProjectMqttViewFrameDecoder.decode(cmdTopic, cmdFrame).orElseThrow();
        assertThat(cmdReply.commandKey()).isEqualTo("switchRelay");
        assertThat(cmdReply.replyId()).isEqualTo("1000");

        // 4. DATA
        String rawText = "{\"raw\":1}";
        String b64 = Base64.getEncoder().encodeToString(rawText.getBytes(StandardCharsets.UTF_8));
        String dataTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.DATA);
        byte[] dataFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"data\":{\"id\":\"msg-1\",\"protocol\":\"MQTT\",\"stream\":\"telemetry_raw\",\"format\":\"JSON\","
                + "\"payloadBytes\":" + rawText.length() + ",\"payloadBase64\":\"" + b64 + "\",\"json\":{\"raw\":1}}}")
                .getBytes(StandardCharsets.UTF_8);
        var dataMsg = (ThingsLinkInboundEvent.DeviceDataMessage) ProjectMqttViewFrameDecoder.decode(dataTopic, dataFrame).orElseThrow();
        assertThat(dataMsg.stream()).isEqualTo("telemetry_raw");
        assertThat(new String(dataMsg.decodedPayload(), StandardCharsets.UTF_8)).isEqualTo(rawText);

        // 5. ALARM
        String alarmTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ALARM);
        byte[] alarmFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"rule\":{\"id\":\"rule-1\",\"name\":null},\"alarm\":{\"ts\":" + ts + ",\"status\":1,\"level\":3}}")
                .getBytes(StandardCharsets.UTF_8);
        var alarmMsg = (ThingsLinkInboundEvent.AlarmEventMessage) ProjectMqttViewFrameDecoder.decode(alarmTopic, alarmFrame).orElseThrow();
        assertThat(alarmMsg.active()).isTrue();
        assertThat(alarmMsg.level()).isEqualTo(3);
        assertThat(alarmMsg.ruleName()).isNull();

        // 6. ONLINE
        String onlineTopic = ProjectMqttViewTopicBuilder.exactEventTopic(viewKey, deviceId, ProjectMqttViewFamily.ONLINE);
        byte[] onlineFrame = ("{\"device\":{\"id\":\"" + deviceId + "\",\"name\":\"Meter-A\"},\"ts\":" + ts
                + ",\"online\":{\"status\":\"online\"}}").getBytes(StandardCharsets.UTF_8);
        var presenceMsg = (ThingsLinkInboundEvent.DevicePresenceMessage) ProjectMqttViewFrameDecoder.decode(onlineTopic, onlineFrame).orElseThrow();
        assertThat(presenceMsg.online()).isTrue();
    }
}
