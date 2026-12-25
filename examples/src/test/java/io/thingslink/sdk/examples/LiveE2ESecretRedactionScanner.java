package io.thingslink.sdk.examples;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 真后端黑盒联调敏感凭据零泄露扫描断言器（测试作用域辅助类）。
 *
 * <p>集中登记联调过程中产生或配置的全部高敏凭据（如 {@code apiKey}、{@code accessToken}、
 * {@code projectKey} 秘密、{@code productSecret}、{@code projectViewSecret}），
 * 对所有 DTO {@code toString()}、日志文本与异常链路执行严格扫描，绝不允许明文凭据外泄。
 */
final class LiveE2ESecretRedactionScanner {

    private final List<NamedSecret> registeredSecrets = new CopyOnWriteArrayList<>();
    private final List<String> capturedLogs = new CopyOnWriteArrayList<>();

    void registerSecret(String label, String secret) {
        if (label == null || label.isBlank() || secret == null) {
            return;
        }
        String trimmed = secret.trim();
        if (trimmed.isEmpty()) {
            return;
        }
        registeredSecrets.add(new NamedSecret(label.trim(), trimmed));
    }

    List<String> findLeakedSecretLabels(String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<String> leaked = new ArrayList<>();
        for (NamedSecret entry : registeredSecrets) {
            if (text.contains(entry.value())) {
                leaked.add(entry.label());
            }
        }
        return List.copyOf(leaked);
    }

    void assertNoSecretLeaked(String context, String text) {
        List<String> leaked = findLeakedSecretLabels(text);
        if (!leaked.isEmpty()) {
            // 断言错误消息仅报告泄露字段标签，绝不回显明文凭据本身
            throw new AssertionError("检测到敏感凭据明文泄露 [context=" + context
                    + ", leakedSecrets=" + String.join(", ", leaked) + "]");
        }
    }

    void assertDtoRedacted(String context, Object dto) {
        if (dto == null) {
            return;
        }
        assertNoSecretLeaked(context, dto.toString());
    }

    void assertThrowableRedacted(String context, Throwable throwable) {
        if (throwable == null) {
            return;
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        inspectThrowable(context, throwable, visited);
    }

    void recordAndVerifyLog(String context, String message) {
        assertNoSecretLeaked(context, message);
        capturedLogs.add(message);
    }

    List<String> capturedLogs() {
        return List.copyOf(capturedLogs);
    }

    private void inspectThrowable(String context, Throwable current, Set<Throwable> visited) {
        if (current == null || !visited.add(current)) {
            return;
        }
        assertNoSecretLeaked(context + ":" + current.getClass().getSimpleName() + ".message", current.getMessage());
        assertNoSecretLeaked(context + ":" + current.getClass().getSimpleName() + ".toString", current.toString());
        inspectThrowable(context, current.getCause(), visited);
        for (Throwable suppressed : current.getSuppressed()) {
            inspectThrowable(context, suppressed, visited);
        }
    }

    private record NamedSecret(String label, String value) {
    }
}
