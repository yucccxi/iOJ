import { useLayoutEffect, useRef } from "react";
import type { SubmissionStatus } from "@/api/types";
import { useCopy } from "@/i18n";

const badges: Record<SubmissionStatus, { label: string; className: string }> = {
  PENDING: { label: "PND", className: "bg-status-pending" },
  // Gray under the flow layer, so PND -> JDG fades in from the same gray.
  JUDGING: { label: "JDG", className: "bg-status-pending" },
  ACCEPTED: { label: "AC", className: "bg-status-ac" },
  WRONG_ANSWER: { label: "WA", className: "bg-status-wa" },
  TIME_LIMIT_EXCEEDED: { label: "TLE", className: "bg-status-tle" },
  MEMORY_LIMIT_EXCEEDED: { label: "MLE", className: "bg-status-mle" },
  OUTPUT_LIMIT_EXCEEDED: { label: "OLE", className: "bg-status-ole" },
  RUNTIME_ERROR: { label: "RE", className: "bg-status-re" },
  COMPILATION_ERROR: { label: "CE", className: "bg-status-ce" },
  CHECKER_ERROR: { label: "CHE", className: "bg-status-che" },
  SYSTEM_ERROR: { label: "SE", className: "bg-status-se" },
};

type StatusBadgeProps = {
  status: SubmissionStatus;
  /** For legends: JDG shows one still frame of its flow. */
  still?: boolean;
};

/** Abbreviated verdict; the full name shows on hover. */
export default function StatusBadge({ status, still }: StatusBadgeProps) {
  const copy = useCopy();
  const ref = useRef<HTMLSpanElement>(null);
  const { label, className } = badges[status];
  const judging = status === "JUDGING";
  const flowing = judging && !still;

  useLayoutEffect(() => {
    const badge = ref.current;
    if (!flowing || !badge) return;
    // CSS starts each flow when its badge turns JDG. Pin it to the page clock so every JDG badge
    // shows the same frame, in a layout effect so the first frame does not jump.
    for (const animation of badge.getAnimations({ subtree: true })) {
      // getAnimations also returns the running opacity fade; pinning that to 0 would end it.
      if (animation instanceof CSSAnimation) animation.startTime = 0;
    }
  }, [flowing]);

  return (
    <span
      ref={ref}
      title={copy.submissionStatus[status]}
      className={`relative flex h-5.5 w-10 shrink-0 cursor-default items-center
        justify-center overflow-hidden rounded-tile font-mono text-badge
        text-status-on ${className}`}
    >
      <span
        aria-hidden="true"
        data-flowing={flowing || undefined}
        className={`judging-flow absolute inset-0 transition-opacity
          duration-300 ${judging ? "" : "opacity-0"}`}
      />
      {/* A flex item, so it is a block container and text-box can trim it. */}
      <span className="relative text-box-cap">{label}</span>
    </span>
  );
}
