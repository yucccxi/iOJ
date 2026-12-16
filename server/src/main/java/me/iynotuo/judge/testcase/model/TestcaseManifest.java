package me.iynotuo.judge.testcase.model;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** On-disk manifest for one problem's current test cases. */
@Data
@NoArgsConstructor
public class TestcaseManifest {

    private long problemId;

    private List<Entry> testcases = new ArrayList<>();

    @Data
    @NoArgsConstructor
    public static class Entry {

        private long id;

        private int ordinal;

        private String bundle;

        private String sha256;

        private long bundleSize;

        private int inputBytes;

        private int outputBytes;

        private String createdAt;
    }
}
