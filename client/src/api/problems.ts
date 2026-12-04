import { queryOptions } from "@tanstack/react-query";
import { ApiError, get } from "@/api/client";
import type { ProblemDetail } from "@/api/types";

/** 3001: no such problem; 3002: not published and the viewer isn't its author or an admin. */
export const problemErrorCodes = { notFound: 3001, unavailable: 3002 } as const;

export function problemQuery(id: number) {
  return queryOptions({
    queryKey: ["problem", id],
    queryFn: ({ signal }) => get<ProblemDetail>(`/problems/${id}`, {}, signal),
    // Retrying a missing or hidden problem only delays the message by the backoff.
    retry: (failureCount, error) =>
      failureCount < 3 &&
      !(
        error instanceof ApiError &&
        Object.values<number>(problemErrorCodes).includes(error.code)
      ),
  });
}
