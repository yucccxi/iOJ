import { BookOpen, Send } from "lucide-react";
import type { ProblemDetail } from "@/api/types";
import AcceptanceCounts from "@/components/ui/AcceptanceCounts";
import Button from "@/components/ui/Button";
import Card from "@/components/ui/Card";
import DifficultyBadge from "@/components/ui/DifficultyBadge";
import Tooltip from "@/components/ui/Tooltip";
import { useCopy } from "@/i18n";
import { acceptanceRate, formatRate, formatSeconds } from "@/lib/format";

/** Limits, acceptance and the two actions; the buttons wait on the code editor and solutions pages. */
export default function ProblemInfoCard({
  problem,
}: {
  problem: ProblemDetail;
}) {
  const copy = useCopy();
  const rate = acceptanceRate(problem.acceptedCount, problem.submitCount);
  const rows = [
    {
      label: copy.problem.timeLimit,
      value: formatSeconds(problem.timeLimitMs),
      valueClassName: "text-fg",
    },
    {
      label: copy.problem.memoryLimit,
      value: `${problem.memoryLimitMb} MB`,
      valueClassName: "text-fg",
    },
    {
      label: copy.problem.acceptanceRate,
      value: formatRate(rate),
      valueClassName: "text-accent-strong",
    },
  ];

  return (
    <Card
      title={copy.problem.info}
      meta={<DifficultyBadge level={problem.difficulty} />}
      className="px-card-x"
    >
      <div className="flex flex-col gap-1.5 pr-2">
        <dl className="flex flex-col gap-card-row-gap">
          {rows.map(({ label, value, valueClassName }) => (
            <div key={label} className="flex items-baseline justify-between">
              <dt className="text-meta text-fg-muted">{label}</dt>
              <dd className={`font-mono text-label ${valueClassName}`}>
                {value}
              </dd>
            </div>
          ))}
        </dl>
        <Tooltip
          label={
            <AcceptanceCounts
              accepted={problem.acceptedCount}
              submitted={problem.submitCount}
            />
          }
          labelClassName="font-mono text-mono-label"
          className="block"
        >
          <span
            className="block h-2 overflow-hidden rounded-full bg-layer-inner"
          >
            <span
              className="block h-full rounded-full bg-accent"
              style={{ width: `${(rate ?? 0) * 100}%` }}
            />
          </span>
        </Tooltip>
      </div>
      <div className="grid grid-cols-2 gap-2.5">
        <Button size="lg" disabled title={copy.problem.comingSoon}>
          <Send size={18} />
          {copy.problem.submit}
        </Button>
        <Button
          size="lg"
          variant="secondary"
          disabled
          title={copy.problem.comingSoon}
        >
          <BookOpen size={18} />
          {copy.problem.solutions}
        </Button>
      </div>
    </Card>
  );
}
