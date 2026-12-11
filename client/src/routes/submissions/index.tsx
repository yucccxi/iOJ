import { keepPreviousData, useQuery } from "@tanstack/react-query";
import { createFileRoute, stripSearchParams } from "@tanstack/react-router";
import { z } from "zod";
import { languagesQuery } from "@/api/catalog";
import { pollWhileJudging, submissionsQuery } from "@/api/submissions";
import { submissionStatuses, type Language } from "@/api/types";
import { userQuery } from "@/api/users";
import FilterField from "@/components/submissions/FilterField";
import StatusFilter from "@/components/submissions/StatusFilter";
import SubmissionTable from "@/components/submissions/SubmissionTable";
import Card from "@/components/ui/Card";
import Pagination from "@/components/ui/Pagination";
import { useCopy } from "@/i18n";
import { formatCount } from "@/lib/format";
import { localProblemCode, parseLocalProblemCode } from "@/lib/problem";

const PAGE_SIZE = 20;
const SKELETON_ROWS = 10;

const searchDefaults = { page: 1 };
const optionalId = z.number().int().positive().optional().catch(undefined);
const searchSchema = z.object({
  page: z
    .number()
    .int()
    .min(1)
    .default(searchDefaults.page)
    .catch(searchDefaults.page),
  userId: optionalId,
  problemId: optionalId,
  status: z.enum(submissionStatuses).optional().catch(undefined),
});

type SubmissionsSearch = z.infer<typeof searchSchema>;

export const Route = createFileRoute("/submissions/")({
  validateSearch: searchSchema,
  search: { middlewares: [stripSearchParams(searchDefaults)] },
  component: SubmissionsPage,
  // Without this the router stays on the previous page until the component chunk downloads,
  // which is noticeable on a first visit. The page's own loading state has the same layout, so
  // a zero minimum cannot flash.
  pendingComponent: Skeleton,
  pendingMs: 0,
  pendingMinMs: 0,
});

const toDisplayNames = (languages: Language[]) =>
  new Map(languages.map((language) => [language.code, language.displayName]));

function parseUserId(text: string) {
  const id = /^\d+$/.test(text) ? Number(text) : 0;
  return id > 0 && Number.isSafeInteger(id) ? id : null;
}

function SubmissionsPage() {
  const copy = useCopy();
  const { page, userId, problemId, status } = Route.useSearch();
  const navigate = Route.useNavigate();

  // Any change to what is listed starts again from the first page.
  function setFilters(change: Partial<SubmissionsSearch>) {
    navigate({ search: (prev) => ({ ...prev, ...change, page: 1 }) });
  }

  const { data: submitter } = useQuery(userQuery(userId));
  const { data: languageNames } = useQuery({
    ...languagesQuery,
    select: toDisplayNames,
  });
  const { data, error, isFetching, isPlaceholderData, refetch } = useQuery({
    ...submissionsQuery({ userId, problemId, status, page, size: PAGE_SIZE }),
    // Keep the previous page on screen while the next one loads.
    placeholderData: keepPreviousData,
    refetchInterval: (query) => pollWhileJudging(query.state.data),
  });

  const filtered =
    userId !== undefined || problemId !== undefined || status !== undefined;

  const message = error ? (
    <>
      {error.message}
      <button
        type="button"
        onClick={() => refetch()}
        className="ml-2 text-accent-strong hover:underline"
      >
        {copy.submissions.retry}
      </button>
    </>
  ) : data && data.items.length === 0 ? (
    filtered ? (
      copy.submissions.noMatch
    ) : (
      copy.submissions.empty
    )
  ) : undefined;

  return (
    <Card
      title={copy.submissions.title}
      meta={
        data && (
          <span className="text-meta text-fg-muted">
            {copy.submissions.total(formatCount(data.total))}
          </span>
        )
      }
    >
      <div className="flex items-center gap-2">
        <FilterField
          label={copy.submissions.user}
          value={
            userId === undefined
              ? undefined
              : (submitter?.nickname ?? copy.account.uid(userId))
          }
          placeholder={copy.submissions.userPlaceholder}
          inputMode="numeric"
          onApply={(text) => {
            const id = parseUserId(text);
            if (id === null) return copy.submissions.invalidUser;
            setFilters({ userId: id });
            return null;
          }}
          onClear={() => setFilters({ userId: undefined })}
        />
        <FilterField
          label={copy.submissions.problem}
          value={
            problemId === undefined ? undefined : localProblemCode(problemId)
          }
          placeholder={copy.submissions.problemPlaceholder}
          onApply={(text) => {
            const id = parseLocalProblemCode(text);
            if (id === null) return copy.submissions.invalidProblem;
            setFilters({ problemId: id });
            return null;
          }}
          onClear={() => setFilters({ problemId: undefined })}
        />
        <StatusFilter
          value={status}
          onChange={(next) => setFilters({ status: next })}
        />
        {filtered && (
          <button
            type="button"
            onClick={() => navigate({ search: {} })}
            className="ml-auto text-meta text-accent-strong hover:underline"
          >
            {copy.submissions.resetFilters}
          </button>
        )}
      </div>

      <div
        className={`transition-opacity
          ${isFetching && isPlaceholderData ? "opacity-60" : ""}`}
      >
        <SubmissionTable
          items={data?.items}
          skeletonRows={SKELETON_ROWS}
          message={message}
          languageNames={languageNames}
          onFilterUser={(id) => setFilters({ userId: id })}
        />
      </div>

      {data && data.total > 0 && (
        <Pagination
          page={page}
          size={PAGE_SIZE}
          total={data.total}
          unit={copy.submissions.unit}
          onPageChange={(next) =>
            navigate({ search: (prev) => ({ ...prev, page: next }) })
          }
        />
      )}
    </Card>
  );
}

const skeletonBar = "animate-pulse rounded-control bg-layer-inner";

// Same geometry as the page before its data arrives: two filter fields, the status button, the
// table header and ten skeleton rows.
function Skeleton() {
  const copy = useCopy();
  return (
    <Card title={copy.submissions.title}>
      <div className="flex items-center gap-2">
        <div className={`h-9 w-55 ${skeletonBar}`} />
        <div className={`h-9 w-55 ${skeletonBar}`} />
        <div className={`h-9 w-25 ${skeletonBar}`} />
      </div>
      <div>
        <div className="h-8.5 rounded-control bg-layer-inner" />
        {Array.from({ length: SKELETON_ROWS }, (_, i) => (
          <div key={i} className="border-b border-line px-3 py-2.5">
            <div className={`h-5.5 ${skeletonBar}`} />
          </div>
        ))}
      </div>
    </Card>
  );
}
