package me.iynotuo.judge;

import me.iynotuo.judge.common.enums.UserRole;
import me.iynotuo.judge.judge.service.JudgeLeaseReaper;
import me.iynotuo.judge.judge.service.JudgeNodeService;
import me.iynotuo.judge.protocol.ProtocolVersion;
import me.iynotuo.judge.protocol.TestcaseBundleFormat;
import me.iynotuo.judge.user.entity.User;
import me.iynotuo.judge.user.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end coverage of the remote judge protocol: key creation, claim, heartbeat, result,
 * idempotency, stale-result rejection, node registry and lease reaping.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:ioj-distributed;MODE=MySQL;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE"
        })
@ActiveProfiles("test")
class DistributedJudgeIntegrationTest extends ApiTestSupport {

    private static final List<String> ALL_LANGUAGES = List.of("JAVA", "CPP", "C", "PYTHON3");

    @Autowired
    private UserMapper userMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JudgeLeaseReaper judgeLeaseReaper;

    @Autowired
    private JudgeNodeService judgeNodeService;

    @Test
    void remoteAgentClaimsJudgesAndReportsResult() throws Exception {
        String adminToken = createAdmin("distadmin");
        long problemId = createProblemWithOneCase(adminToken);
        long submissionId = submitAcceptedJava(adminToken, problemId);

        JsonNode createdKey = post("/api/v1/admin/judge-keys", adminToken, Map.of("name", "judge-1"));
        assertThat(createdKey.path("code").asInt()).isZero();
        String judgeKey = createdKey.path("data").path("key").asString();
        assertThat(judgeKey).startsWith("jsk_");

        JsonNode bootstrap = get("/internal/judge/config", judgeKey);
        assertThat(bootstrap.path("code").asInt()).isZero();
        assertThat(bootstrap.path("data").path("protocolVersion").asInt()).isPositive();
        assertThat(bootstrap.path("data").path("requiredLanguages").toString()).contains("JAVA");
        assertThat(bootstrap.path("data").path("languages").path("JAVA").path("probeCommands").size())
                .isPositive();
        assertThat(bootstrap.path("data").path("checkerEnabled").asBoolean()).isTrue();
        assertThat(bootstrap.path("data").path("checkerProbeCommands").size()).isPositive();

        // A normal user cannot create agent keys.
        JsonNode registerBob = post("/api/v1/auth/register", null, Map.of(
                "username", "distbob", "email", "distbob@example.com", "password", "password123"));
        String bobToken = post("/api/v1/auth/login", null,
                Map.of("account", "distbob", "password", "password123"))
                .path("data").path("token").asString();
        assertThat(exchange(request("/api/v1/admin/judge-keys")
                .POST(body(Map.of("name", "bob-key"))), bobToken).statusCode()).isEqualTo(403);
        assertThat(exchange(request("/api/v1/admin/judge-keys")
                .POST(body(Map.of("name", "anon-key"))), null).statusCode()).isEqualTo(401);

        // Node heartbeat registers the agent and its language capability.
        JsonNode heartbeat = post("/internal/judge/nodes/heartbeat", judgeKey, Map.of(
                "nodeId", "judge-1",
                "hostname", "judge-test",
                "version", "0.0.1",
                "languages", ALL_LANGUAGES,
                "maxConcurrency", 1,
                "runningTasks", 0,
                "isolateVersion", "test"));
        assertThat(heartbeat.path("code").asInt()).isZero();
        assertThat(heartbeat.path("data").path("offlineSeconds").asInt()).isPositive();

        // Every agent must declare every language configured on the server.
        HttpResponse<String> missingLanguage = exchange(
                request("/internal/judge/tasks/claim")
                        .POST(body(Map.of("nodeId", "judge-1", "maxTasks", 1,
                                "languages", List.of("JAVA"), "protocolVersion", ProtocolVersion.CURRENT))),
                judgeKey);
        assertThat(missingLanguage.statusCode()).isEqualTo(409);

        // Claim one task. The response must include the code, a fencing token and testcase refs.
        JsonNode claim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "judge-1",
                "maxTasks", 1,
                "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(claim.path("code").asInt()).isZero();
        JsonNode tasks = claim.path("data").path("tasks");
        assertThat(tasks.size()).isEqualTo(1);
        JsonNode task = tasks.get(0);
        String claimToken = task.path("claimToken").asString();
        assertThat(claimToken).isNotBlank();
        assertThat(task.path("submissionId").asLong()).isEqualTo(submissionId);
        assertThat(task.path("problemId").asLong()).isEqualTo(problemId);
        assertThat(task.has("bundleSha256")).isFalse();
        assertThat(task.has("testcaseBundleUrl")).isFalse();
        JsonNode refs = task.path("testcaseRefs");
        assertThat(refs.size()).isEqualTo(1);
        JsonNode ref = refs.get(0);
        long testcaseId = ref.path("id").asLong();
        assertThat(ref.path("ordinal").asInt()).isEqualTo(1);
        assertThat(ref.path("size").asLong()).isPositive();
        String bundleSha256 = ref.path("sha256").asString();
        assertThat(bundleSha256).matches("[0-9a-f]{64}");

        // The per-testcase endpoint returns a ZIP with random .in/.out entries.
        HttpResponse<byte[]> zipResponse = client.send(request("/internal/judge/tasks/" + submissionId
                        + "/testcases/" + testcaseId
                        + "?claimToken=" + claimToken
                        + "&sha256=" + bundleSha256)
                        .header("Authorization", "Bearer " + judgeKey)
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(zipResponse.statusCode()).isEqualTo(200);
        assertThat(zipResponse.headers().firstValue("Content-Type").orElse(""))
                .contains("application/zip");
        String actualSha256 = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(zipResponse.body()));
        assertThat(actualSha256).isEqualTo(bundleSha256);
        String zippedInput = null;
        String zippedOutput = null;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(zipResponse.body()))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (TestcaseBundleFormat.isInputEntry(entry.getName())) {
                    zippedInput = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                } else if (TestcaseBundleFormat.isOutputEntry(entry.getName())) {
                    zippedOutput = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        assertThat(zippedInput).isEqualTo("1 2\n");
        assertThat(zippedOutput).isEqualTo("3\n");
        assertThat(get("/api/v1/submissions/" + submissionId, adminToken)
                .path("data").path("status").asString()).isEqualTo("JUDGING");

        // Heartbeat renews the lease.
        JsonNode taskHeartbeat = post("/internal/judge/tasks/" + submissionId + "/heartbeat", judgeKey, Map.of(
                "nodeId", "judge-1",
                "claimToken", claimToken,
                "runningTasks", 1,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(taskHeartbeat.path("data").path("cancel").asBoolean()).isFalse();
        assertThat(taskHeartbeat.path("data").path("leaseSeconds").asInt()).isPositive();

        // Report the result.
        Map<String, Object> result = Map.of(
                "claimToken", claimToken,
                "status", "ACCEPTED",
                "timeUsedMs", 5,
                "memoryUsedKb", 1024,
                "cases", List.of(
                        Map.of("ordinal", 1, "status", "ACCEPTED", "timeUsedMs", 5, "memoryUsedKb", 1024),
                        Map.of("ordinal", 2, "status", "ACCEPTED", "timeUsedMs", 6, "memoryUsedKb", 2048)));
        JsonNode reported = post("/internal/judge/tasks/" + submissionId + "/result", judgeKey, result);
        assertThat(reported.path("code").asInt()).isZero();

        JsonNode detail = get("/api/v1/submissions/" + submissionId, adminToken);
        assertThat(detail.path("data").path("status").asString()).isEqualTo("ACCEPTED");
        assertThat(detail.path("data").path("cases").size()).isEqualTo(2);
        assertThat(get("/api/v1/problems/" + problemId, adminToken)
                .path("data").path("acceptedCount").asInt()).isEqualTo(1);

        // The same result can be delivered twice; accepted_count must not double.
        JsonNode duplicate = post("/internal/judge/tasks/" + submissionId + "/result", judgeKey, result);
        assertThat(duplicate.path("code").asInt()).isZero();
        assertThat(get("/api/v1/problems/" + problemId, adminToken)
                .path("data").path("acceptedCount").asInt()).isEqualTo(1);

        // A rejudge with fewer cases must update ordinal 1 and delete ordinal 2 without a delete-all.
        jdbcTemplate.update("UPDATE submissions SET status = 'JUDGING', judged_at = NULL WHERE id = ?",
                submissionId);
        Map<String, Object> rejudge = Map.of(
                "claimToken", claimToken,
                "status", "WRONG_ANSWER",
                "timeUsedMs", 3,
                "cases", List.of(Map.of(
                        "ordinal", 1,
                        "status", "WRONG_ANSWER",
                        "timeUsedMs", 3,
                        "message", "rejudged")));
        JsonNode rejudged = post("/internal/judge/tasks/" + submissionId + "/result", judgeKey, rejudge);
        assertThat(rejudged.path("code").asInt()).isZero();
        JsonNode rejudgedDetail = get("/api/v1/submissions/" + submissionId, adminToken);
        assertThat(rejudgedDetail.path("data").path("status").asString()).isEqualTo("WRONG_ANSWER");
        assertThat(rejudgedDetail.path("data").path("cases").size()).isEqualTo(1);
        assertThat(rejudgedDetail.path("data").path("cases").get(0).path("status").asString())
                .isEqualTo("WRONG_ANSWER");
        assertThat(rejudgedDetail.path("data").path("cases").get(0).path("message").asString())
                .isEqualTo("rejudged");

        // A stale claim token is rejected.
        long secondSubmission = submitAcceptedJava(adminToken, problemId);
        JsonNode secondClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "judge-1", "maxTasks", 1, "languages", ALL_LANGUAGES, "protocolVersion", ProtocolVersion.CURRENT));
        String secondToken = secondClaim.path("data").path("tasks").get(0).path("claimToken").asString();
        Map<String, Object> staleResult = Map.of(
                "claimToken", secondToken + "-stale",
                "status", "ACCEPTED",
                "cases", List.of());
        HttpResponse<String> stale = exchange(
                request("/internal/judge/tasks/" + secondSubmission + "/result")
                        .POST(body(staleResult)), judgeKey);
        assertThat(stale.statusCode()).isEqualTo(409);

        boolean judgeNodeFound = false;
        for (JsonNode node : get("/api/v1/admin/judge-nodes", adminToken).path("data")) {
            if ("judge-1".equals(node.path("nodeId").asString())) {
                judgeNodeFound = true;
                break;
            }
        }
        assertThat(judgeNodeFound).isTrue();

        // Expired leases are requeued, not left in JUDGING forever.
        long thirdSubmission = submitAcceptedJava(adminToken, problemId);
        JsonNode thirdClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "judge-1", "maxTasks", 1, "languages", ALL_LANGUAGES, "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(thirdClaim.path("data").path("tasks").size()).isEqualTo(1);
        jdbcTemplate.update("UPDATE submissions SET lease_expires_at = ? WHERE id = ?",
                LocalDateTime.now().minusSeconds(5), thirdSubmission);
        judgeLeaseReaper.reap();
        assertThat(get("/api/v1/submissions/" + thirdSubmission, adminToken)
                .path("data").path("status").asString()).isEqualTo("PENDING");

        // Requeued ids must be back in the in-memory queue and claimable again.
        JsonNode thirdReclaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "judge-1", "maxTasks", 1, "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(thirdReclaim.path("data").path("tasks").size()).isEqualTo(1);
        assertThat(thirdReclaim.path("data").path("tasks").get(0).path("submissionId").asLong())
                .isEqualTo(thirdSubmission);
    }

    @Test
    void releasedTaskCanBeClaimedAgain() throws Exception {
        String adminToken = createAdmin("releaseadmin");
        long problemId = createProblemWithOneCase(adminToken);
        long submissionId = submitCpp(adminToken, problemId);

        JsonNode createdKey = post("/api/v1/admin/judge-keys", adminToken, Map.of("name", "release-key"));
        String judgeKey = createdKey.path("data").path("key").asString();
        post("/internal/judge/nodes/heartbeat", judgeKey, Map.of(
                "nodeId", "release-node",
                "hostname", "judge-test",
                "version", "0.0.1",
                "languages", ALL_LANGUAGES,
                "maxConcurrency", 1,
                "runningTasks", 0,
                "isolateVersion", "test"));

        JsonNode firstClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "release-node", "maxTasks", 1, "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(firstClaim.path("data").path("tasks").size()).isEqualTo(1);
        String claimToken = firstClaim.path("data").path("tasks").get(0).path("claimToken").asString();
        assertThat(firstClaim.path("data").path("tasks").get(0).path("submissionId").asLong())
                .isEqualTo(submissionId);

        JsonNode released = post("/internal/judge/tasks/" + submissionId + "/release", judgeKey,
                Map.of("claimToken", claimToken, "reason", "test release"));
        assertThat(released.path("code").asInt()).isZero();

        JsonNode secondClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "release-node", "maxTasks", 1, "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(secondClaim.path("data").path("tasks").size()).isEqualTo(1);
        assertThat(secondClaim.path("data").path("tasks").get(0).path("submissionId").asLong())
                .isEqualTo(submissionId);
        assertThat(secondClaim.path("data").path("tasks").get(0).path("claimToken").asString())
                .isNotEqualTo(claimToken);
    }

    @Test
    void replacesTestcasesAndChangesRefs() throws Exception {
        String adminToken = createAdmin("replaceadmin");
        long problemId = createProblemWithOneCase(adminToken);
        long firstSubmission = submitCpp(adminToken, problemId);

        JsonNode createdKey = post("/api/v1/admin/judge-keys", adminToken, Map.of("name", "replace-key"));
        String judgeKey = createdKey.path("data").path("key").asString();
        post("/internal/judge/nodes/heartbeat", judgeKey, Map.of(
                "nodeId", "replace-node",
                "hostname", "judge-test",
                "version", "0.0.1",
                "languages", ALL_LANGUAGES,
                "maxConcurrency", 1,
                "runningTasks", 0,
                "isolateVersion", "test"));

        JsonNode firstClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "replace-node",
                "maxTasks", 1,
                "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(firstClaim.path("data").path("tasks").size()).isEqualTo(1);
        JsonNode firstTask = firstClaim.path("data").path("tasks").get(0);
        assertThat(firstTask.path("submissionId").asLong()).isEqualTo(firstSubmission);
        JsonNode firstRef = firstTask.path("testcaseRefs").get(0);
        long firstTestcaseId = firstRef.path("id").asLong();
        String firstHash = firstRef.path("sha256").asString();
        assertThat(firstHash).matches("[0-9a-f]{64}");

        JsonNode replaced = put("/api/v1/problems/" + problemId + "/testcases", adminToken,
                List.of(Map.of("input", "2 3\n", "output", "5\n")));
        assertThat(replaced.path("code").asInt()).isZero();

        long secondSubmission = submitCpp(adminToken, problemId);
        JsonNode secondClaim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "replace-node",
                "maxTasks", 1,
                "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(secondClaim.path("data").path("tasks").size()).isEqualTo(1);
        JsonNode secondTask = secondClaim.path("data").path("tasks").get(0);
        assertThat(secondTask.path("submissionId").asLong()).isEqualTo(secondSubmission);
        JsonNode secondRef = secondTask.path("testcaseRefs").get(0);
        String secondHash = secondRef.path("sha256").asString();
        assertThat(secondHash).matches("[0-9a-f]{64}").isNotEqualTo(firstHash);
        assertThat(secondRef.path("id").asLong()).isNotEqualTo(firstTestcaseId);

        String secondClaimToken = secondTask.path("claimToken").asString();
        HttpResponse<byte[]> downloaded = client.send(request("/internal/judge/tasks/" + secondSubmission
                        + "/testcases/" + secondRef.path("id").asLong()
                        + "?claimToken=" + secondClaimToken
                        + "&sha256=" + secondHash)
                        .header("Authorization", "Bearer " + judgeKey)
                        .GET()
                        .build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(downloaded.statusCode()).isEqualTo(200);

        // The previous testcase id no longer exists after the full replacement.
        HttpResponse<String> oldBundle = exchange(request("/internal/judge/tasks/" + secondSubmission
                        + "/testcases/" + firstTestcaseId
                        + "?claimToken=" + secondClaimToken
                        + "&sha256=" + firstHash)
                        .header("Authorization", "Bearer " + judgeKey)
                        .GET(), null);
        assertThat(oldBundle.statusCode()).isEqualTo(409);
    }

    @Test
    void marksStaleOnlineNodesOfflineByPrimaryKey() throws Exception {
        String adminToken = createAdmin("nodeadmin");
        JsonNode createdKey = post("/api/v1/admin/judge-keys", adminToken, Map.of("name", "offline-key"));
        String judgeKey = createdKey.path("data").path("key").asString();
        JsonNode heartbeat = post("/internal/judge/nodes/heartbeat", judgeKey, Map.of(
                "nodeId", "stale-node",
                "hostname", "judge-test",
                "version", "0.0.1",
                "languages", ALL_LANGUAGES,
                "maxConcurrency", 1,
                "runningTasks", 0,
                "isolateVersion", "test"));
        assertThat(heartbeat.path("code").asInt()).isZero();

        LocalDateTime staleHeartbeat = LocalDateTime.now().minusMinutes(10);
        jdbcTemplate.update("UPDATE judge_nodes SET last_heartbeat_at = ? WHERE id = ?",
                staleHeartbeat, "stale-node");

        judgeNodeService.markOfflineNodes();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM judge_nodes WHERE id = ?", String.class, "stale-node"))
                .isEqualTo("OFFLINE");
        LocalDateTime updatedAt = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM judge_nodes WHERE id = ?", LocalDateTime.class, "stale-node");
        assertThat(updatedAt).isAfter(LocalDateTime.now().minusMinutes(1));
    }

    @Test
    void failsExpiredLeaseAfterMaxAttempts() throws Exception {
        String adminToken = createAdmin("leaseadmin");
        long problemId = createProblemWithOneCase(adminToken);
        long submissionId = submitCpp(adminToken, problemId);

        JsonNode createdKey = post("/api/v1/admin/judge-keys", adminToken, Map.of("name", "lease-key"));
        String judgeKey = createdKey.path("data").path("key").asString();
        post("/internal/judge/nodes/heartbeat", judgeKey, Map.of(
                "nodeId", "lease-node",
                "hostname", "judge-test",
                "version", "0.0.1",
                "languages", ALL_LANGUAGES,
                "maxConcurrency", 1,
                "runningTasks", 0,
                "isolateVersion", "test"));

        JsonNode claim = post("/internal/judge/tasks/claim", judgeKey, Map.of(
                "nodeId", "lease-node",
                "maxTasks", 1,
                "languages", ALL_LANGUAGES,
                "protocolVersion", ProtocolVersion.CURRENT));
        assertThat(claim.path("data").path("tasks").size()).isEqualTo(1);
        assertThat(claim.path("data").path("tasks").get(0).path("submissionId").asLong())
                .isEqualTo(submissionId);

        jdbcTemplate.update("UPDATE submissions SET lease_expires_at = ?, attempt_count = ? WHERE id = ?",
                LocalDateTime.now().minusSeconds(5), 3, submissionId);

        judgeLeaseReaper.reap();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM submissions WHERE id = ?", String.class, submissionId))
                .isEqualTo("SYSTEM_ERROR");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT judge_message FROM submissions WHERE id = ?", String.class, submissionId))
                .isEqualTo("判题机多次领取任务后未回报结果，任务已终止");
    }

    private String createAdmin(String username) throws Exception {
        post("/api/v1/auth/register", null, Map.of(
                "username", username,
                "email", username + "@example.com",
                "password", "password123"));
        User user = userMapper.findByUsername(username);
        userMapper.updateRole(user.getId(), UserRole.ADMIN, LocalDateTime.now());
        return post("/api/v1/auth/login", null,
                Map.of("account", username, "password", "password123"))
                .path("data").path("token").asString();
    }

    private long createProblemWithOneCase(String adminToken) throws Exception {
        JsonNode created = post("/api/v1/problems", adminToken, Map.of(
                "title", "Distributed A+B",
                "difficulty", "EASY",
                "description", "计算 a+b",
                "timeLimitMs", 2000,
                "memoryLimitMb", 256,
                "samples", List.of(Map.of("input", "1 2\n", "output", "3\n"))));
        long problemId = created.path("data").path("id").asLong();
        JsonNode testcases = put("/api/v1/problems/" + problemId + "/testcases", adminToken,
                List.of(Map.of("input", "1 2\n", "output", "3\n")));
        assertThat(testcases.path("data").size()).isEqualTo(1);
        return problemId;
    }

    private long submitAcceptedJava(String adminToken, long problemId) throws Exception {
        JsonNode submitted = post("/api/v1/submissions", adminToken, Map.of(
                "problemId", problemId,
                "language", "JAVA",
                "code", "public class Main { public static void main(String[] args) { System.out.println(3); } }"));
        assertThat(submitted.path("code").asInt()).isZero();
        return submitted.path("data").path("id").asLong();
    }

    private long submitCpp(String adminToken, long problemId) throws Exception {
        JsonNode submitted = post("/api/v1/submissions", adminToken, Map.of(
                "problemId", problemId,
                "language", "CPP",
                "code", "#include <iostream>\nint main() { std::cout << 5; }\n"));
        assertThat(submitted.path("code").asInt()).isZero();
        return submitted.path("data").path("id").asLong();
    }
}
