package me.iynotuo.judge.testcase;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.assertj.core.api.Assertions.assertThat;

class FileSystemTestcaseRepositoryTest {

    @TempDir
    Path tempDir;

    @Test
    void storesEachTestcaseAsARandomlyNamedZipWithHash() throws Exception {
        FileSystemTestcaseRepository repository = repository();

        List<TestcaseInfo> cases = repository.replace(1L, List.of(
                new TestcaseInput("1 2\n", "3\n"),
                new TestcaseInput("4 5\n", "9\n")));

        assertThat(cases).extracting(TestcaseInfo::ordinal).containsExactly(1, 2);
        assertThat(cases).extracting(TestcaseInfo::inputBytes).containsExactly(4, 4);
        assertThat(cases).extracting(TestcaseInfo::outputBytes).containsExactly(2, 2);

        Path problemDir = tempDir.resolve("1");
        List<Path> bundles;
        try (var files = Files.list(problemDir)) {
            bundles = files.filter(path -> path.getFileName().toString().endsWith(".zip")).toList();
        }
        assertThat(bundles).hasSize(2);
        assertThat(bundles).allSatisfy(bundle -> {
            String name = bundle.getFileName().toString();
            assertThat(name).matches("[0-9a-f]{32}\\.zip");
            assertThat(name).isNotIn("1.zip", "2.zip");
        });

        for (Path bundle : bundles) {
            try (ZipInputStream zip = new ZipInputStream(Files.newInputStream(bundle))) {
                ZipEntry entry;
                while ((entry = zip.getNextEntry()) != null) {
                    assertThat(entry.getName()).matches("[0-9a-f]{32}\\.(in|out)");
                }
            }
        }

        List<TestcaseRef> refs = repository.listRefs(1L);
        assertThat(refs).hasSize(2);
        for (TestcaseRef ref : refs) {
            TestcaseBundle bundle = repository.findBundle(1L, ref.id()).orElseThrow();
            assertThat(hashOf(bundle)).isEqualTo(ref.sha256());
            assertThat(bundle.size()).isEqualTo(ref.size());
        }
        TestcaseContent content = repository.findContent(1L, cases.get(0).id()).orElseThrow();
        assertThat(content.input()).isEqualTo("1 2\n");
        assertThat(content.output()).isEqualTo("3\n");
    }

    @Test
    void deletingMiddleOrdinalKeepsLaterOrdinalsAndOtherHashesStable() throws Exception {
        FileSystemTestcaseRepository repository = repository();
        List<TestcaseInfo> original = repository.replace(2L, List.of(
                new TestcaseInput("a\n", "1\n"),
                new TestcaseInput("b\n", "2\n"),
                new TestcaseInput("c\n", "3\n")));
        String firstHash = hashOf(repository.findBundle(2L, original.get(0).id()).orElseThrow());
        String thirdHash = hashOf(repository.findBundle(2L, original.get(2).id()).orElseThrow());

        repository.delete(2L, original.get(1).id());

        assertThat(repository.list(2L)).extracting(TestcaseInfo::ordinal).containsExactly(1, 3);
        assertThat(hashOf(repository.findBundle(2L, original.get(0).id()).orElseThrow()))
                .isEqualTo(firstHash);
        assertThat(hashOf(repository.findBundle(2L, original.get(2).id()).orElseThrow()))
                .isEqualTo(thirdHash);

        TestcaseInfo added = repository.add(2L, "d\n", "4\n", 100);
        assertThat(added.ordinal()).isEqualTo(4);
    }

    @Test
    void replacesAllTestcasesAndDeletesOldBundles() throws Exception {
        FileSystemTestcaseRepository repository = repository();
        List<TestcaseInfo> first = repository.replace(3L, List.of(
                new TestcaseInput("old\n", "old\n")));
        long oldId = first.get(0).id();

        List<TestcaseInfo> second = repository.replace(3L, List.of(
                new TestcaseInput("new\n", "new\n")));

        assertThat(second).hasSize(1);
        assertThat(second.get(0).id()).isNotEqualTo(oldId);
        assertThat(repository.findBundle(3L, oldId)).isEmpty();
        try (var files = Files.list(tempDir.resolve("3"))) {
            assertThat(files.filter(path -> path.getFileName().toString().endsWith(".zip")).count())
                    .isEqualTo(1);
        }
        assertThat(repository.list(3L)).hasSize(1);
    }

    @Test
    void enforcesMaxTestcasesInsideTheProblemLock() throws Exception {
        FileSystemTestcaseRepository repository = repository();
        repository.replace(4L, List.of(new TestcaseInput("a\n", "1\n")));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () -> repository.add(4L, "b\n", "2\n", 1))
                .isInstanceOf(TestcaseLimitExceededException.class);
        assertThat(repository.count(4L)).isEqualTo(1);
    }

    private FileSystemTestcaseRepository repository() {
        TestcaseRepositoryProperties properties = new TestcaseRepositoryProperties();
        properties.setRoot(tempDir.toString());
        return new FileSystemTestcaseRepository(properties);
    }

    private String hashOf(TestcaseBundle bundle) throws Exception {
        try (bundle) {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(bundle.stream().readAllBytes()));
        }
    }
}
