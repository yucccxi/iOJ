package me.iynotuo.judge.problem.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Size;

/**
 * Uploads or clears the interactor source of an interactive problem.
 *
 * <p>An empty or blank code clears the interactor. The source is C++ compiled with
 * {@code g++ -O2 -std=c++17}.</p>
 *
 * @param code interactor source, or {@code null}/blank to remove it
 */
public record InteractorSaveRequest(

        @Size(max = 65_536, message = "交互器代码不能超过 64KB")
        @Schema(nullable = true)
        String code
) {
}
