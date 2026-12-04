import { queryOptions } from "@tanstack/react-query";
import { get } from "@/api/client";
import type { Page, SubmissionStatus, SubmissionSummary } from "@/api/types";

/** All filters are ANDed; results come newest first. */
export type SubmissionParams = {
  problemId?: number;
  userId?: number;
  status?: SubmissionStatus;
  page?: number;
  size?: number;
};

export function submissionsQuery(params: SubmissionParams) {
  return queryOptions({
    queryKey: ["submissions", params],
    queryFn: ({ signal }) =>
      get<Page<SubmissionSummary>>("/submissions", params, signal),
  });
}

/** Not judged yet, so the result can still change. */
export function isJudging(status: SubmissionStatus) {
  return status === "PENDING" || status === "JUDGING";
}
