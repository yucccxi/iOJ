import type { ReactNode } from "react";
import { Link } from "@tanstack/react-router";
import type { SubmissionSummary } from "@/api/types";
import Avatar from "@/components/ui/Avatar";
import StatusBadge from "@/components/ui/StatusBadge";
import { useCopy } from "@/i18n";
import { formatDateTime, formatMemory } from "@/lib/format";
import { localProblemCode } from "@/lib/problem";

// Widths include the 16px column gap (12px row inset on the outer edges).
const columns = [
  { key: "id", className: "w-31" },
  { key: "problem", className: "" },
  { key: "status", className: "w-20" },
  { key: "language", className: "w-36.5" },
  { key: "time", className: "w-23" },
  { key: "memory", className: "w-25" },
  { key: "submitter", className: "w-41.5" },
  { key: "submittedAt", className: "w-44" },
] as const;
const cell = "border-b border-line py-2.5 pl-4 first:pl-3 last:pr-3";
const mono = "font-mono text-mono-label";

function timeUsed(item: SubmissionSummary) {
  if (item.timeUsedMs === null) return "—";
  // The judge stops a run at the limit, so the recorded time is a lower bound.
  return item.status === "TIME_LIMIT_EXCEEDED"
    ? `>${item.timeUsedMs} ms`
    : `${item.timeUsedMs} ms`;
}

type SubmissionTableProps = {
  items: SubmissionSummary[] | undefined;
  /** Rows to sketch while the first page loads. */
  skeletonRows: number;
  /** Shown in place of rows; takes priority over items. */
  message?: ReactNode;
  /** `Language.code` to display name; codes missing from it show as they are. */
  languageNames: Map<string, string> | undefined;
  onFilterUser: (userId: number) => void;
};

export default function SubmissionTable({
  items,
  skeletonRows,
  message,
  languageNames,
  onFilterUser,
}: SubmissionTableProps) {
  const copy = useCopy();
  return (
    <table className="w-full table-fixed border-separate border-spacing-0">
      <colgroup>
        {columns.map((column) => (
          <col key={column.key} className={column.className} />
        ))}
      </colgroup>
      <thead>
        <tr className="text-left text-caption text-fg-subtle">
          {columns.map((column) => (
            <th
              key={column.key}
              scope="col"
              className="bg-layer-inner py-2 pl-4 font-normal
                first:rounded-l-control first:pl-3 last:rounded-r-control
                last:pr-3"
            >
              {column.key === "status" ? (
                // Centered over the badge rather than the whole column.
                <span className="block w-10 text-center">
                  {copy.submissions.columns.status}
                </span>
              ) : (
                copy.submissions.columns[column.key]
              )}
            </th>
          ))}
        </tr>
      </thead>
      <tbody>
        {message ? (
          <tr>
            <td
              colSpan={columns.length}
              className="py-12 text-center text-meta text-fg-muted"
            >
              {message}
            </td>
          </tr>
        ) : items ? (
          items.map((item) => (
            <tr key={item.id} className="group/row relative hover:bg-hover">
              <td className={`${cell} ${mono} text-fg-muted`}>R{item.id}</td>
              <td className={cell}>
                <div className="flex min-w-0 items-baseline gap-2">
                  <span className={`shrink-0 ${mono} text-fg-subtle`}>
                    {localProblemCode(item.problemId)}
                  </span>
                  <Link
                    to="/problems/$problemId"
                    params={{ problemId: item.problemId }}
                    // Stretched over the row so the whole row opens the problem.
                    className="truncate text-field text-fg
                      group-hover/row:text-accent-strong after:absolute
                      after:inset-0 after:z-1 focus-visible:outline-none
                      focus-visible:after:rounded-control
                      focus-visible:after:ring-2
                      focus-visible:after:ring-accent-ring"
                  >
                    {item.problemTitle}
                  </Link>
                </div>
              </td>
              <td className={cell}>
                <StatusBadge status={item.status} />
              </td>
              <td className={`${cell} truncate text-meta text-fg-muted`}>
                {languageNames?.get(item.language) ?? item.language}
              </td>
              <td className={`${cell} ${mono} text-fg-muted`}>
                {timeUsed(item)}
              </td>
              <td className={`${cell} ${mono} text-fg-muted`}>
                {item.memoryUsedKb === null
                  ? "—"
                  : formatMemory(item.memoryUsedKb)}
              </td>
              <td className={cell}>
                {/* Above the row's stretched link. */}
                <button
                  type="button"
                  title={copy.submissions.filterByUser(item.userNickname)}
                  onClick={() => onFilterUser(item.userId)}
                  className="relative z-10 flex max-w-full items-center gap-2
                    text-label text-fg hover:text-accent-strong"
                >
                  <Avatar name={item.userNickname} size="sm" />
                  <span className="truncate">{item.userNickname}</span>
                </button>
              </td>
              <td className={`${cell} ${mono} text-fg-subtle`}>
                <time dateTime={item.createdAt}>
                  {formatDateTime(item.createdAt)}
                </time>
              </td>
            </tr>
          ))
        ) : (
          Array.from({ length: skeletonRows }, (_, i) => (
            <tr key={i}>
              <td colSpan={columns.length} className={cell}>
                <div
                  className="h-5.5 animate-pulse rounded-control bg-layer-inner"
                />
              </td>
            </tr>
          ))
        )}
      </tbody>
    </table>
  );
}
