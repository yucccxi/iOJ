package me.iynotuo.judge.problem.mapper;

import me.iynotuo.judge.common.enums.ProblemStatus;
import me.iynotuo.judge.problem.entity.Problem;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.time.LocalDateTime;
import java.util.List;

/**
 * Data access for problems.
 */
@Mapper
public interface ProblemMapper {

    int insert(Problem problem);

    int update(Problem problem);

    int deleteById(@Param("id") Long id);

    Problem findById(@Param("id") Long id);

    /**
     * Locks one problem row for the duration of the surrounding transaction.
     *
     * <p>Mutations of problem type, checker/interactor source and publication status acquire this lock
     * first so concurrent requests observe a serial order and cannot violate the type/source
     * invariants.</p>
     *
     * @param id problem id
     * @return the locked problem, or {@code null} when it does not exist
     */
    Problem findByIdForUpdate(@Param("id") Long id);

    List<ProblemSummaryRow> findPage(ProblemCriteria criteria);

    long countPage(ProblemCriteria criteria);

    /**
     * Atomically increments the submit counter only while the problem is still PUBLISHED.
     *
     * @param id problem id
     * @return number of affected rows; zero means the problem is missing or no longer published
     */
    int increaseSubmitCountIfPublished(@Param("id") Long id);

    /**
     * Atomically increments the accepted counter only while the problem is still PUBLISHED.
     *
     * @param id problem id
     * @return number of affected rows; zero means the problem is missing or no longer published
     */
    int increaseAcceptedCountIfPublished(@Param("id") Long id);

    int updateStatus(@Param("id") Long id,
                     @Param("status") ProblemStatus status,
                     @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Reads the custom checker source of one problem.
     *
     * <p>Kept separate from {@link #findById} on purpose: the public problem detail path uses
     * {@code findById}, and the checker source must never end up in a response visible to
     * contestants.</p>
     *
     * @param problemId problem id
     * @return the checker source, or {@code null} when the problem uses the built-in comparator
     */
    String findCheckerCode(@Param("problemId") Long problemId);

    /**
     * Replaces or clears the custom checker source.
     *
     * @param id          problem id
     * @param checkerCode checker source, or {@code null} to fall back to the built-in comparator
     * @param updatedAt   timestamp written to {@code updated_at}
     * @return the number of affected rows
     */
    int updateChecker(@Param("id") Long id,
                      @Param("checkerCode") String checkerCode,
                      @Param("updatedAt") LocalDateTime updatedAt);

    /**
     * Reads the interactor source of one problem.
     *
     * @param problemId problem id
     * @return the interactor source, or {@code null} when no interactor is configured
     */
    String findInteractorCode(@Param("problemId") Long problemId);

    /**
     * Replaces or clears the interactor source.
     *
     * @param id             problem id
     * @param interactorCode interactor source, or {@code null} to clear it
     * @param updatedAt      timestamp written to {@code updated_at}
     * @return the number of affected rows
     */
    int updateInteractor(@Param("id") Long id,
                         @Param("interactorCode") String interactorCode,
                         @Param("updatedAt") LocalDateTime updatedAt);
}
