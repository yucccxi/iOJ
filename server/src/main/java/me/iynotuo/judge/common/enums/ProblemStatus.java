package me.iynotuo.judge.common.enums;

/**
 * Problem publication status.
 * DRAFT: visible to the author and administrators only and the only status that can be edited;
 * PENDING_REVIEW: waiting for review; PUBLISHED: live.
 */
public enum ProblemStatus {
    DRAFT,
    PENDING_REVIEW,
    PUBLISHED;

    public boolean visibleToPublic() {
        return this == PUBLISHED;
    }
}
