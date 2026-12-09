import type { ProblemDetail } from "@/api/types";
import { useCopy } from "@/i18n";
import { localProblemCode } from "@/lib/problem";

/** Code, title and uploader; the statement and the submit form both open with it, so switching keeps the top in place. */
export default function ProblemHeading({
  problem,
}: {
  problem: ProblemDetail;
}) {
  const copy = useCopy();
  return (
    <header className="flex flex-col gap-2.5">
      <h1 className="text-display text-fg">
        <span className="mr-3 text-accent-muted">
          {localProblemCode(problem.id)}
        </span>
        {problem.title}
      </h1>
      <p className="text-meta text-fg-subtle">
        {copy.problem.uploader(problem.authorNickname)}
      </p>
      <div className="h-px bg-line" />
    </header>
  );
}
