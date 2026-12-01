package me.iynotuo.judge.protocol;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Locks the wire shape of the internal judge protocol.
 *
 * <p>Both the main server and remote judge agents depend on these records being serializable with
 * Jackson 3. A round trip catches accidental field renames or missing record components before an
 * agent is upgraded independently.</p>
 */
class JudgeProtocolTest {

    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void taskRoundTripsThroughJson() throws Exception {
        JudgeTask task = new JudgeTask(
                500L,
                500L,
                42L,
                "claim-token",
                300,
                Language.JAVA,
                "public class Main {}",
                1000,
                256,
                new JudgeLanguageConfig("Main.java", "javac Main.java", "java Main", null, 2.0, 64, 256,
                        false, List.of("javac -version")),
                null,
                List.of(new JudgeTestcaseRef(7L, 1, "a".repeat(64), 1234)));

        String encoded = json.writeValueAsString(task);
        assertThat(json.readTree(encoded).has("testcases")).isFalse();
        assertThat(json.readTree(encoded).has("testcaseBundleUrl")).isFalse();
        assertThat(json.readTree(encoded).has("bundleSha256")).isFalse();
        assertThat(json.readTree(encoded).path("testcaseRefs").size()).isEqualTo(1);
        JudgeTask decoded = json.readValue(encoded, JudgeTask.class);

        assertThat(decoded).isEqualTo(task);
    }

    @Test
    void resultRoundTripsThroughJson() throws Exception {
        JudgeResult result = new JudgeResult(
                "claim-token",
                SubmissionStatus.WRONG_ANSWER,
                12,
                1024,
                null,
                null,
                List.of(new JudgeCaseResult(1, SubmissionStatus.WRONG_ANSWER, 12, 1024, "expected 3")));

        String encoded = json.writeValueAsString(result);
        JudgeResult decoded = json.readValue(encoded, JudgeResult.class);

        assertThat(decoded).isEqualTo(result);
    }

    @Test
    void nullListsBecomeEmptyLists() {
        assertThat(new JudgeTaskClaimResponse(null).tasks()).isEmpty();
        assertThat(new JudgeResult(null, SubmissionStatus.SYSTEM_ERROR, null, null, null, "boom", null).cases())
                .isEmpty();
    }

    @Test
    void protocolVersionIsPositive() {
        assertThat(ProtocolVersion.CURRENT).isPositive();
    }

    @Test
    void bootstrapConfigRoundTripsThroughJson() throws Exception {
        JudgeLanguageConfig language = new JudgeLanguageConfig(
                "Main.java", "javac Main.java", "java Main", null, 2.0, 64, 256,
                false, List.of("javac -version", "java -version"));
        JudgeBootstrapConfig config = new JudgeBootstrapConfig(
                ProtocolVersion.CURRENT, "config-hash", List.of(Language.JAVA),
                java.util.Map.of(Language.JAVA, language), true, List.of("g++ --version"));

        String encoded = json.writeValueAsString(config);
        JudgeBootstrapConfig decoded = json.readValue(encoded, JudgeBootstrapConfig.class);

        assertThat(decoded).isEqualTo(config);
        assertThat(decoded.languages().get(Language.JAVA).probeCommands()).hasSize(2);
    }
}
