import type { ReactNode } from "react";
import { useQuery } from "@tanstack/react-query";
import { Link, useParams, useSearch } from "@tanstack/react-router";
import { SquarePlus } from "lucide-react";
import { userQuery } from "@/api/users";
import AccountMenu from "@/components/AccountMenu";
import SectionSwitcher from "@/components/SectionSwitcher";
import { useCopy } from "@/i18n";
import { localProblemCode } from "@/lib/problem";
import logoUrl from "@/assets/logo.svg";

function Crumb({ children }: { children: ReactNode }) {
  return (
    <>
      <span aria-hidden="true" className="text-body text-fg-subtle">
        /
      </span>
      <span aria-current="page" className="text-field text-fg-muted">
        {children}
      </span>
    </>
  );
}

// Waits for the nickname so the crumb doesn't flash the UID first.
function SubmitterCrumb({ userId }: { userId: number }) {
  const copy = useCopy();
  const { data: user, isError } = useQuery(userQuery(userId));
  if (!user && !isError) return null;
  return (
    <Crumb>
      {copy.submissions.byUser(user?.nickname ?? copy.account.uid(userId))}
    </Crumb>
  );
}

export default function Header() {
  const copy = useCopy();
  const problemId = useParams({
    strict: false,
    select: (params) => params.problemId,
  });
  const submitterId = useSearch({
    strict: false,
    select: (search) => search.userId,
  });
  return (
    <header className="flex h-11 items-center justify-between">
      <nav
        aria-label={copy.nav.breadcrumb}
        className="flex items-center gap-2.5"
      >
        <Link
          to="/"
          className="flex items-center gap-2 text-card tracking-tight text-fg"
        >
          <img src={logoUrl} alt="" className="size-7" />
          iOJ
        </Link>
        <span aria-hidden="true" className="text-body text-fg-subtle">
          /
        </span>
        <SectionSwitcher />
        {/* null is an invalid id, which the page shows as not found. */}
        {typeof problemId === "number" && (
          <Crumb>{localProblemCode(problemId)}</Crumb>
        )}
        {submitterId !== undefined && <SubmitterCrumb userId={submitterId} />}
      </nav>

      <div className="flex items-center gap-3">
        <Link
          to="/problems/new"
          className="flex items-center gap-1.5 rounded-control bg-secondary px-3
            py-1.5 text-label text-fg"
        >
          <SquarePlus />
          {copy.nav.contribute}
        </Link>
        <AccountMenu />
      </div>
    </header>
  );
}
