package me.iynotuo.judge.problem.dto;

/**
 * The interactor source of one interactive problem, returned to the author and to administrators only.
 *
 * @param code interactor source, or an empty string when no interactor is configured
 */
public record InteractorDetailVO(String code) {
}
