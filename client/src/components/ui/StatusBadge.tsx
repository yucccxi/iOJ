import type { SubmissionStatus } from "@/api/types";
import { useCopy } from "@/i18n";

const badges: Record<SubmissionStatus, { label: string; className: string }> = {
  PENDING: { label: "JDG", className: "bg-status-pending" },
  JUDGING: { label: "JDG", className: "bg-status-pending" },
  ACCEPTED: { label: "AC", className: "bg-status-ac" },
  WRONG_ANSWER: { label: "WA", className: "bg-status-wa" },
  TIME_LIMIT_EXCEEDED: { label: "TLE", className: "bg-status-tle" },
  MEMORY_LIMIT_EXCEEDED: { label: "MLE", className: "bg-status-mle" },
  OUTPUT_LIMIT_EXCEEDED: { label: "OLE", className: "bg-status-mle" },
  RUNTIME_ERROR: { label: "RE", className: "bg-status-re" },
  COMPILATION_ERROR: { label: "CE", className: "bg-status-ce" },
  // Orange like TLE: the judge failed, not the submitted code.
  CHECKER_ERROR: { label: "SE", className: "bg-status-tle" },
  SYSTEM_ERROR: { label: "SE", className: "bg-status-tle" },
};

/** Abbreviated verdict; the full name shows on hover. */
export default function StatusBadge({ status }: { status: SubmissionStatus }) {
  const copy = useCopy();
  const { label, className } = badges[status];
  return (
    <span
      title={copy.submissionStatus[status]}
      className={`flex h-5.5 w-10 shrink-0 items-center justify-center
        rounded-tile font-mono text-badge text-status-on ${className}`}
    >
      {/* A flex item, so it is a block container and text-box can trim it. */}
      <span className="text-box-cap">{label}</span>
    </span>
  );
}
