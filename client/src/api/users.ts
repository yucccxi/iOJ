import { queryOptions } from "@tanstack/react-query";
import { get } from "@/api/client";
import type { UserProfile } from "@/api/types";

/** Disabled while `id` is undefined. */
export function userQuery(id: number | undefined) {
  return queryOptions({
    queryKey: ["users", id],
    queryFn: ({ signal }) => get<UserProfile>(`/users/by-id/${id}`, {}, signal),
    enabled: id !== undefined,
    staleTime: 5 * 60_000,
  });
}
