import { queryOptions } from "@tanstack/react-query";
import { get, post } from "@/api/client";
import type {
  Page,
  SubmissionDetail,
  SubmissionStatus,
  SubmissionSummary,
} from "@/api/types";

/** 3003: the problem has no test data yet; 4002: the language is turned off; 4003: the code is over the length limit. */
export const submitErrorCodes = {
  noTestData: 3003,
  languageDisabled: 4002,
  codeTooLong: 4003,
} as const;

/** `language` is a `Language.code`. */
export type SubmitBody = { problemId: number; language: string; code: string };

/** Queues the code for judging; it comes back `PENDING`, so poll for the result. Each call creates a new submission. */
export function submitCode(body: SubmitBody) {
  return post<SubmissionDetail>("/submissions", body);
}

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

/** `refetchInterval` for a list: poll every second while any row is still being judged. */
export function pollWhileJudging(page: Page<SubmissionSummary> | undefined) {
  return page?.items.some((item) => isJudging(item.status)) ? 1000 : false;
}
