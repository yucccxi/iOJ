import { useQuery } from "@tanstack/react-query";
import { Link } from "@tanstack/react-router";
import { ArrowRight } from "lucide-react";
import { useSession } from "@/api/auth";
import { languagesQuery } from "@/api/catalog";
import { isJudging, submissionsQuery } from "@/api/submissions";
import type { Language, SubmissionSummary } from "@/api/types";
import Card from "@/components/ui/Card";
import StatusBadge from "@/components/ui/StatusBadge";
import { useCopy } from "@/i18n";
import { formatMemory, formatRelativeTime, formatSeconds } from "@/lib/format";

const RECENT = 5;
const JUDGING_POLL_MS = 1000;

const toDisplayNames = (languages: Language[]) =>
  new Map(languages.map((language) => [language.code, language.displayName]));

function usage(item: SubmissionSummary, timeLimitMs: number) {
  // The judge stops a run at the limit, so the recorded time says less than "over the limit".
  const time =
    item.status === "TIME_LIMIT_EXCEEDED"
      ? `> ${formatSeconds(timeLimitMs)}`
      : item.timeUsedMs === null
        ? "—"
        : `${item.timeUsedMs} ms`;
  const memory =
    item.memoryUsedKb === null ? "—" : formatMemory(item.memoryUsedKb);
  return `${time} · ${memory}`;
}

type RecentSubmissionsCardProps = { problemId: number; timeLimitMs: number };

/** The viewer's latest submissions to this problem, polled while any is being judged. */
export default function RecentSubmissionsCard({
  problemId,
  timeLimitMs,
}: RecentSubmissionsCardProps) {
  const copy = useCopy();
  const { signedIn, user } = useSession();
  const { data: languageNames } = useQuery({
    ...languagesQuery,
    select: toDisplayNames,
  });
  const { data: page } = useQuery({
    ...submissionsQuery({ problemId, userId: user?.id, size: RECENT }),
    enabled: user !== undefined,
    refetchInterval: (query) =>
      query.state.data?.items.some((item) => isJudging(item.status))
        ? JUDGING_POLL_MS
        : false,
  });

  return (
    <Card
      title={copy.problem.mySubmissions}
      meta={
        <span className="text-caption text-fg-subtle">
          {copy.problem.recent(RECENT)}
        </span>
      }
    >
      {!signedIn ? (
        <p className="text-meta text-fg-subtle">
          {copy.problem.signInToView}
          <Link to="/login" className="ml-2 text-accent-strong hover:underline">
            {copy.problem.signIn}
          </Link>
        </p>
      ) : !page ? (
        <div className="flex flex-col gap-2">
          {Array.from({ length: 3 }, (_, i) => (
            <div
              key={i}
              className="h-14.75 animate-pulse rounded-tile bg-layer-inner"
            />
          ))}
        </div>
      ) : page.items.length === 0 ? (
        <p className="text-meta text-fg-subtle">{copy.problem.noSubmissions}</p>
      ) : (
        <>
          <ul className="flex flex-col gap-2">
            {page.items.map((item) => (
              <li
                key={item.id}
                className="flex items-center gap-3 rounded-tile bg-layer-inner
                  px-3 py-2.5"
              >
                <StatusBadge status={item.status} />
                <div className="flex min-w-0 flex-1 flex-col gap-px">
                  <span className="truncate text-label text-fg">
                    {languageNames?.get(item.language) ?? item.language}
                  </span>
                  <span className="font-mono text-mono-meta text-fg-subtle">
                    {usage(item, timeLimitMs)}
                  </span>
                </div>
                <time
                  dateTime={item.createdAt}
                  className="shrink-0 text-caption text-fg-subtle"
                >
                  {formatRelativeTime(item.createdAt)}
                </time>
              </li>
            ))}
          </ul>
          <Link
            to="/submissions"
            className="flex items-center justify-center gap-1 text-label
              text-accent-strong hover:underline"
          >
            {copy.problem.viewAllSubmissions}
            <ArrowRight size={14} />
          </Link>
        </>
      )}
    </Card>
  );
}
