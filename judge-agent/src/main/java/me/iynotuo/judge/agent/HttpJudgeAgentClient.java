package me.iynotuo.judge.agent;

import me.iynotuo.judge.protocol.JudgeApiResponse;
import me.iynotuo.judge.protocol.JudgeBootstrapConfig;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Locale;
import java.util.function.BooleanSupplier;

/**
 * HTTP implementation for the endpoints that remain outside the WebSocket control plane.
 */
@Component
public class HttpJudgeAgentClient implements JudgeAgentClient {

    private final AgentProperties properties;
    private final JsonMapper json;
    private final HttpClient httpClient;
    private final String baseUrl;

    public HttpJudgeAgentClient(AgentProperties properties, JsonMapper json) {
        this.properties = properties;
        this.json = json;
        this.baseUrl = trimTrailingSlash(properties.getServerUrl());
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, properties.getRequestTimeoutSeconds())))
                .build();
    }

    @Override
    public JudgeBootstrapConfig fetchConfig() {
        return get("/internal/judge/config",
                new TypeReference<JudgeApiResponse<JudgeBootstrapConfig>>() {
                });
    }

    @Override
    public void downloadTestcase(Long taskId, String claimToken, long testcaseId, String sha256,
                                 Path target, BooleanSupplier cancelled)
            throws TestcaseChangedException {
        requireKey();
        String path = "/internal/judge/tasks/" + taskId + "/testcases/" + testcaseId
                + "?claimToken=" + claimToken + "&sha256=" + sha256;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(Math.max(1, properties.getRequestTimeoutSeconds())))
                    .header("Authorization", "Bearer " + properties.getKey().trim())
                    .header("Accept", "application/zip")
                    .GET()
                    .build();
            HttpResponse<InputStream> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream body = response.body()) {
                if (response.statusCode() == 409) {
                    throw new TestcaseChangedException("测试用例已更新，需要重新领取任务");
                }
                if (response.statusCode() < 200 || response.statusCode() >= 300) {
                    throw new AgentClientException("HTTP " + response.statusCode() + ": "
                            + new String(body.readAllBytes(), StandardCharsets.UTF_8));
                }
                String contentType = response.headers().firstValue("Content-Type").orElse("");
                if (!contentType.toLowerCase(Locale.ROOT).contains("zip")) {
                    throw new AgentClientException("主服务器未返回 ZIP 测试数据: Content-Type=" + contentType);
                }
                try (OutputStream out = Files.newOutputStream(target,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = body.read(buffer)) >= 0) {
                        if (cancelled != null && cancelled.getAsBoolean()) {
                            throw new TaskCancelledException();
                        }
                        out.write(buffer, 0, read);
                    }
                }
            }
        } catch (TestcaseChangedException | AgentClientException | TaskCancelledException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AgentClientException("下载测试数据失败: " + ex.getMessage(), ex);
        }
    }

    private <T> T get(String path, TypeReference<JudgeApiResponse<T>> responseType) {
        requireKey();
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(Math.max(1, properties.getRequestTimeoutSeconds())))
                    .header("Authorization", "Bearer " + properties.getKey().trim())
                    .GET()
                    .build();
            return execute(request, responseType);
        } catch (AgentClientException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new AgentClientException("调用主服务器失败: " + ex.getMessage(), ex);
        }
    }

    private <T> T execute(HttpRequest request, TypeReference<JudgeApiResponse<T>> responseType)
            throws Exception {
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AgentClientException("HTTP " + response.statusCode() + ": " + response.body());
        }
        if (response.body() == null || response.body().isBlank()) {
            return null;
        }
        JudgeApiResponse<T> envelope = json.readValue(response.body(), responseType);
        if (envelope.code() != 0) {
            throw new AgentClientException("业务错误 " + envelope.code() + ": " + envelope.message());
        }
        return envelope.data();
    }

    private void requireKey() {
        if (properties.getKey() == null || properties.getKey().isBlank()) {
            throw new IllegalStateException("ioj.agent.key 未配置，无法访问主服务器");
        }
    }

    private String trimTrailingSlash(String value) {
        if (value == null || value.isBlank()) {
            return "http://127.0.0.1:8080";
        }
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * Transport failure; the agent loop decides whether to retry or back off.
     */
    public static class AgentClientException extends RuntimeException {

        public AgentClientException(String message) {
            super(message);
        }

        public AgentClientException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
