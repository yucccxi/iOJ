package me.iynotuo.judge;

import me.iynotuo.judge.common.enums.UserRole;
import me.iynotuo.judge.judge.service.PendingSubmissionQueue;
import me.iynotuo.judge.judge.service.PendingSubmissionRecovery;
import me.iynotuo.judge.protocol.Language;
import me.iynotuo.judge.protocol.ProtocolVersion;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Real-MySQL regression for the concurrent claim path.
 *
 * <p>The old batch {@code SELECT ... FOR UPDATE} deadlocked at the default REPEATABLE READ
 * isolation level. This test keeps that default and starts eight claimants against a backlog of
 * 2000 PENDING rows. The queue is seeded through the same startup recovery path used in production,
 * because direct SQL inserts bypass the submission-created event.</p>
 *
 * <p>The test is skipped when Docker is unavailable; the rest of the suite still runs on H2.</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class MySqlClaimConcurrencyIntegrationTest extends ApiTestSupport {

    private static final int TOTAL = 2_000;
    private static final int AGENTS = 8;
    private static final int MAX_TASKS = 10;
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

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PendingSubmissionRecovery recovery;

    @Autowired
    private PendingSubmissionQueue pendingQueue;

    @Test
    @Timeout(180)
    void eightAgentsClaimAllPendingSubmissionsWithoutDeadlocks() throws Exception {
        String adminToken = createAdmin("mysqladmin");
        long problemId = createProblemWithOneCase(adminToken);
        long userId = userMapper.findByUsername("mysqladmin").getId();

        seedPendingSubmissions(problemId, userId, TOTAL);
        recovery.recover();
        assertThat(pendingQueue.size()).isEqualTo(TOTAL);

        List<String> judgeKeys = new ArrayList<>();
        List<String> nodeIds = new ArrayList<>();
        for (int i = 0; i < AGENTS; i++) {
            String key = post("/api/v1/admin/judge-keys", adminToken,
                    java.util.Map.of("name", "mysql-claim-" + i)).path("data").path("key").asString();
            judgeKeys.add(key);
            nodeIds.add("mysql-claim-node-" + i);
        }

        Set<Long> claimed = ConcurrentHashMap.newKeySet();
        Set<String> tokens = ConcurrentHashMap.newKeySet();
        ConcurrentLinkedQueue<String> errors = new ConcurrentLinkedQueue<>();
        AtomicInteger duplicates = new AtomicInteger();
        AtomicInteger claimedCount = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(AGENTS);
        CountDownLatch start = new CountDownLatch(1);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);

        try {
            for (int i = 0; i < AGENTS; i++) {
                String key = judgeKeys.get(i);
                String nodeId = nodeIds.get(i);
                pool.execute(() -> {
                    try {
                        start.await();
                        while (claimedCount.get() < TOTAL && System.nanoTime() < deadline) {
                            JsonNode body = claim(key, nodeId, MAX_TASKS);
                            if (body == null) {
                                continue;
                            }
                            JsonNode tasks = body.path("data").path("tasks");
                            if (tasks.isEmpty()) {
                                Thread.sleep(5);
                                continue;
                            }
                            for (JsonNode task : tasks) {
                                long id = task.path("submissionId").asLong();
                                String token = task.path("claimToken").asString();
                                if (!claimed.add(id)) {
                                    duplicates.incrementAndGet();
                                } else {
                                    claimedCount.incrementAndGet();
                                }
                                if (!tokens.add(token)) {
                                    duplicates.incrementAndGet();
                                }
                            }
                        }
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    } catch (Exception ex) {
                        errors.add(ex.getClass().getSimpleName() + ": " + ex.getMessage());
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertThat(pool.awaitTermination(150, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }

        assertThat(errors).as("claim errors").isEmpty();
        assertThat(duplicates.get()).as("duplicate submissions or tokens").isZero();
        assertThat(claimedCount.get()).isEqualTo(TOTAL);
        assertThat(claimed).hasSize(TOTAL);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM submissions WHERE status='PENDING'", Long.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM submissions WHERE status='JUDGING'", Long.class))
                .isEqualTo(TOTAL);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM submissions WHERE attempt_count = 1", Long.class))
                .isEqualTo(TOTAL);
        assertThat(pendingQueue.size()).isZero();
    }

    private JsonNode claim(String key, String nodeId, int maxTasks) {
        try {
            HttpResponse<String> response = exchange(request("/internal/judge/tasks/claim")
                    .POST(body(java.util.Map.of(
                            "nodeId", nodeId,
                            "maxTasks", maxTasks,
                            "languages", ALL_LANGUAGES,
                            "protocolVersion", ProtocolVersion.CURRENT))), key);
            if (response.statusCode() != 200) {
                throw new IllegalStateException("claim HTTP " + response.statusCode() + ": " + response.body());
            }
            JsonNode body = JSON.readTree(response.body());
            if (body.path("code").asInt() != 0) {
                throw new IllegalStateException("claim business error: " + response.body());
            }
            return body;
        } catch (Exception ex) {
            throw new IllegalStateException("claim failed: " + ex.getMessage(), ex);
        }
    }

    private void seedPendingSubmissions(long problemId, long userId, int count) {
        List<Object[]> rows = new ArrayList<>(count);
        Language[] languages = Language.values();
        for (int i = 0; i < count; i++) {
            rows.add(new Object[]{
                    problemId,
                    userId,
                    languages[i % languages.length].name(),
                    "int main() { return 0; }",
                    "PENDING",
                    LocalDateTime.now()
            });
        }
        jdbcTemplate.batchUpdate(
                "INSERT INTO submissions (problem_id, user_id, language, code, status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                rows);
    }

    private String createAdmin(String username) throws Exception {
        post("/api/v1/auth/register", null, java.util.Map.of(
                "username", username, "email", username + "@example.com", "password", "password123"));
        User user = userMapper.findByUsername(username);
        userMapper.updateRole(user.getId(), UserRole.ADMIN, LocalDateTime.now());
        return post("/api/v1/auth/login", null,
                java.util.Map.of("account", username, "password", "password123"))
                .path("data").path("token").asString();
    }

    private long createProblemWithOneCase(String adminToken) throws Exception {
        JsonNode created = post("/api/v1/problems", adminToken, java.util.Map.of(
                "title", "MySQL Claim A+B",
                "difficulty", "EASY",
                "description", "计算 a+b",
                "timeLimitMs", 2000,
                "memoryLimitMb", 256,
                "samples", List.of(java.util.Map.of("input", "1 2\n", "output", "3\n"))));
        long problemId = created.path("data").path("id").asLong();
        put("/api/v1/problems/" + problemId + "/testcases", adminToken,
                List.of(java.util.Map.of("input", "1 2\n", "output", "3\n")));
        return problemId;
    }
}
