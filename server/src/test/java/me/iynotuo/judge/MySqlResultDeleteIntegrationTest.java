package me.iynotuo.judge;

import me.iynotuo.judge.common.enums.UserRole;
import me.iynotuo.judge.protocol.ProtocolVersion;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-MySQL regression for the ACCEPTED result vs problem deletion deadlock.
 *
 * <p>Before the fix, the result transaction locked the submission row and then updated
 * {@code problems.accepted_count}, while problem deletion locked the problem row and cascaded into
 * the submission. The opposite lock order produced a deadlock in 19 of 20 rounds.</p>
 *
 * <p>{@code accepted_count} is now updated by an AFTER_COMMIT listener, so the result transaction
 * releases the submission locks before touching the problem row. A result may legitimately return
 * 200, 404 (delete won) or 409 (claim became stale); it must not return 500. Skipped without
 * Docker.</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class MySqlResultDeleteIntegrationTest extends ApiTestSupport {

    private static final int ROUNDS = 20;
    private static final List<String> ALL_LANGUAGES = List.of("JAVA", "CPP", "C", "PYTHON3");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> 20);
    }

    @Autowired
    private UserMapper userMapper;

    @Test
    @Timeout(180)
    void acceptedResultAndProblemDeleteDoNotDeadlock() throws Exception {
        String adminToken = createAdmin("resultdeleteadmin");
        String judgeKey = post("/api/v1/admin/judge-keys", adminToken,
                Map.of("name", "result-delete-key")).path("data").path("key").asString();
        String nodeId = "result-delete-node";

        for (int round = 1; round <= ROUNDS; round++) {
            long problemId = createProblemWithOneCase(adminToken, round);
            long submissionId = submitCpp(adminToken, problemId);

            JsonNode claim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                    "nodeId", nodeId,
                    "maxTasks", 1,
                    "languages", ALL_LANGUAGES,
                    "protocolVersion", ProtocolVersion.CURRENT));
            assertThat(claim.path("data").path("tasks").size()).isEqualTo(1);
            String claimToken = claim.path("data").path("tasks").get(0).path("claimToken").asString();
            assertThat(claim.path("data").path("tasks").get(0).path("submissionId").asLong())
                    .isEqualTo(submissionId);

            Map<String, Object> result = Map.of(
                    "claimToken", claimToken,
                    "status", "ACCEPTED",
                    "timeUsedMs", 5,
                    "memoryUsedKb", 1024,
                    "cases", List.of(Map.of(
                            "ordinal", 1,
                            "status", "ACCEPTED",
                            "timeUsedMs", 5,
                            "memoryUsedKb", 1024)));

            CountDownLatch start = new CountDownLatch(1);
            AtomicReference<HttpResponse<String>> resultResponse = new AtomicReference<>();
            AtomicReference<HttpResponse<String>> deleteResponse = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();

            Thread resultThread = new Thread(() -> {
                try {
                    start.await();
                    resultResponse.set(exchange(
                            request("/internal/judge/tasks/" + submissionId + "/result")
                                    .POST(body(result)), judgeKey));
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }, "result-" + round);

            Thread deleteThread = new Thread(() -> {
                try {
                    start.await();
                    deleteResponse.set(exchange(
                            request("/api/v1/problems/" + problemId).DELETE(), adminToken));
                } catch (Throwable ex) {
                    failure.compareAndSet(null, ex);
                }
            }, "delete-" + round);

            resultThread.start();
            deleteThread.start();
            start.countDown();
            resultThread.join(TimeUnit.SECONDS.toMillis(60));
            deleteThread.join(TimeUnit.SECONDS.toMillis(60));

            assertThat(failure.get()).as("round %d thread failure", round).isNull();
            assertThat(resultResponse.get()).as("round %d result response", round).isNotNull();
            assertThat(deleteResponse.get()).as("round %d delete response", round).isNotNull();

            int resultStatus = resultResponse.get().statusCode();
            assertThat(resultStatus)
                    .as("round %d result status, body=%s", round, resultResponse.get().body())
                    .isIn(200, 404, 409);
            assertThat(deleteResponse.get().statusCode())
                    .as("round %d delete status, body=%s", round, deleteResponse.get().body())
                    .isEqualTo(200);
        }
    }

    private String createAdmin(String username) throws Exception {
        post("/api/v1/auth/register", null, Map.of(
                "username", username, "email", username + "@example.com", "password", "password123"));
        User user = userMapper.findByUsername(username);
        userMapper.updateRole(user.getId(), UserRole.ADMIN, LocalDateTime.now());
        return post("/api/v1/auth/login", null,
                Map.of("account", username, "password", "password123"))
                .path("data").path("token").asString();
    }

    private long createProblemWithOneCase(String adminToken, int round) throws Exception {
        JsonNode created = post("/api/v1/problems", adminToken, Map.of(
                "title", "Result Delete A+B " + round,
                "difficulty", "EASY",
                "description", "计算 a+b",
                "timeLimitMs", 2000,
                "memoryLimitMb", 256,
                "samples", List.of(Map.of("input", "1 2\n", "output", "3\n"))));
        long problemId = created.path("data").path("id").asLong();
        put("/api/v1/problems/" + problemId + "/testcases", adminToken,
                List.of(Map.of("input", "1 2\n", "output", "3\n")));
        return problemId;
    }

    private long submitCpp(String adminToken, long problemId) throws Exception {
        JsonNode submitted = post("/api/v1/submissions", adminToken, Map.of(
                "problemId", problemId,
                "language", "CPP",
                "code", "#include <iostream>\nint main() { std::cout << 3; }\n"));
        assertThat(submitted.path("code").asInt()).isZero();
        return submitted.path("data").path("id").asLong();
    }
}
