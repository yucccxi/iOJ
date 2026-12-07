import type { ReactNode } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link, createFileRoute } from "@tanstack/react-router";
import { z } from "zod";
import { ApiError } from "@/api/client";
import { problemErrorCodes, problemQuery } from "@/api/problems";
import ProblemInfoCard from "@/components/problem/ProblemInfoCard";
import ProblemStatement from "@/components/problem/ProblemStatement";
import ProblemTagsCard from "@/components/problem/ProblemTagsCard";
import RecentSubmissionsCard from "@/components/problem/RecentSubmissionsCard";
import Layer from "@/components/ui/Layer";
import { useCopy } from "@/i18n";

// null renders the not-found state here instead of the router's bare 404.
const problemIdSchema = z.coerce
  .number()
  .int()
  .positive()
  .nullable()
  .catch(null);

export const Route = createFileRoute("/problems/$problemId")({
  params: {
    parse: ({ problemId }) => ({ problemId: problemIdSchema.parse(problemId) }),
    stringify: ({ problemId }) => ({ problemId: String(problemId) }),
  },
  staticData: { narrowLayout: true },
  component: ProblemDetailPage,
});

function ProblemDetailPage() {
  const copy = useCopy();
  const { problemId } = Route.useParams();
  if (problemId === null) {
    return <Message>{copy.problem.notFound}</Message>;
  }
  return <ProblemDetail id={problemId} />;
}

function ProblemDetail({ id }: { id: number }) {
  const copy = useCopy();
  const { data: problem, error, refetch } = useQuery(problemQuery(id));

  if (error) {
    const known =
      error instanceof ApiError &&
      (error.code === problemErrorCodes.notFound ||
        error.code === problemErrorCodes.unavailable);
    if (known) {
      return (
        <Message>
          {error.code === problemErrorCodes.notFound
            ? copy.problem.notFound
            : copy.problem.unavailable}
        </Message>
      );
    }
    return (
      <Message
        action={
          <button
            type="button"
            onClick={() => refetch()}
            className="text-accent-strong hover:underline"
          >
            {copy.problem.retry}
          </button>
        }
      >
        {error.message}
      </Message>
    );
  }

  if (!problem) return <Skeleton />;

  return (
    <div className="flex items-start gap-5 max-lg:flex-col">
      <ProblemStatement problem={problem} />
      <aside
        className="flex w-82.5 shrink-0 flex-col gap-grid-gap max-lg:w-full"
      >
        <ProblemInfoCard problem={problem} />
        <ProblemTagsCard tags={problem.tags} />
        <RecentSubmissionsCard
          problemId={problem.id}
          timeLimitMs={problem.timeLimitMs}
        />
      </aside>
    </div>
  );
}

type MessageProps = {
  children: ReactNode;
  /** Defaults to a link back to the problem list. */
  action?: ReactNode;
};

function Message({ children, action }: MessageProps) {
  const copy = useCopy();
  return (
    <Layer
      as="article"
      className="flex flex-col items-center gap-2 px-12 py-16 text-meta
        text-fg-muted"
    >
      <p>{children}</p>
      {action ?? (
        <Link to="/problems" className="text-accent-strong hover:underline">
          {copy.problem.backToList}
        </Link>
      )}
    </Layer>
  );
}

const skeletonLines = ["w-full", "w-full", "w-2/3", "w-full", "w-5/6"];

function Skeleton() {
  return (
    <div className="flex items-start gap-5 max-lg:flex-col">
      <Layer
        as="article"
        className="flex min-w-0 flex-1 flex-col gap-3.5 px-10 py-8
          max-lg:w-full"
      >
        <div className="h-10 w-1/2 animate-pulse rounded-tile bg-layer-inner" />
        <div
          className="mb-6 h-5 w-1/4 animate-pulse rounded-tile bg-layer-inner"
        />
        {skeletonLines.map((width, i) => (
          <div
            key={i}
            className={`h-4 animate-pulse rounded-tile bg-layer-inner ${width}`}
          />
        ))}
      </Layer>
      <aside
        className="flex w-82.5 shrink-0 flex-col gap-grid-gap max-lg:w-full"
      >
        <Layer className="h-69 animate-pulse" />
        <Layer className="h-41 animate-pulse" />
      </aside>
    </div>
  );
}
