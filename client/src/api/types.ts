// Hand-written from docs/api/frontend until the backend publishes an OpenAPI schema.

export type Page<T> = { items: T[]; total: number; page: number; size: number };

/** UNKNOWN only appears on external problems without a rating. */
export const difficulties = ["EASY", "MEDIUM", "HARD", "UNKNOWN"] as const;
export type Difficulty = (typeof difficulties)[number];

export type TagRef = { id: number; name: string };

export type Tag = TagRef & { problemCount: number };

/** `LOCAL` is reserved for problems uploaded here; the others are external platforms. */
export type Scope = {
  id: number;
  name: string;
  problemCount: number;
  createdAt: string;
};

export type CatalogItem = {
  /** Row id in the local or the external table, so only unique together with the scope. */
  id: number;
  title: string;
  /** The platform's own number, e.g. `CF_2278G`; null for local problems and when it can't be derived. */
  code: string | null;
  /** External problems derive it from their rating. */
  difficulty: Difficulty;
  /** Contest time in UTC+8 without a zone suffix; only external problems may have one. */
  time: string | null;
  /** 0 when unrated. Scales differ by scope, so values aren't comparable across scopes. */
  rating: number;
  scopeId: number;
  /** `LOCAL` for problems uploaded here. */
  scopeName: string;
  /** Only external problems have one. */
  url: string | null;
  submitCount: number;
  acceptedCount: number;
  authorId: number | null;
  authorNickname: string | null;
  tags: TagRef[];
  createdAt: string;
};

export type Sample = {
  /** Starts at 1. */
  ordinal: number;
  input: string;
  output: string;
  explanation: string | null;
};

export type ProblemStatus = "DRAFT" | "PENDING_REVIEW" | "PUBLISHED" | "HIDDEN";

/** `GET /problems/{id}`; only problems uploaded here have one. */
export type ProblemDetail = {
  id: number;
  title: string;
  difficulty: Difficulty;
  rating: number;
  /** Markdown with KaTeX; sanitize before rendering. */
  description: string;
  inputFormat: string | null;
  outputFormat: string | null;
  hint: string | null;
  scopeId: number;
  scopeName: string;
  timeLimitMs: number;
  memoryLimitMb: number;
  status: ProblemStatus;
  authorId: number;
  authorNickname: string;
  tags: TagRef[];
  samples: Sample[];
  submitCount: number;
  acceptedCount: number;
  /** Also false when signed out, so it can't tell "not attempted". */
  solved: boolean;
  createdAt: string;
  updatedAt: string;
  hasChecker: boolean;
};

export const submissionStatuses = [
  "PENDING",
  "JUDGING",
  "ACCEPTED",
  "WRONG_ANSWER",
  "TIME_LIMIT_EXCEEDED",
  "MEMORY_LIMIT_EXCEEDED",
  "OUTPUT_LIMIT_EXCEEDED",
  "RUNTIME_ERROR",
  "COMPILATION_ERROR",
  "CHECKER_ERROR",
  "SYSTEM_ERROR",
] as const;
export type SubmissionStatus = (typeof submissionStatuses)[number];

/** A row of `GET /submissions`; the list never carries code or per-case results. */
export type SubmissionSummary = {
  id: number;
  problemId: number;
  problemTitle: string;
  userId: number;
  userNickname: string;
  /** A `Language.code`. */
  language: string;
  status: SubmissionStatus;
  timeUsedMs: number | null;
  memoryUsedKb: number | null;
  createdAt: string;
};

/** Judging stops at the first failed case, so a failed submission can list fewer cases than the problem has. */
export type SubmissionCase = {
  /** Starts at 1. */
  ordinal: number;
  status: SubmissionStatus;
  timeUsedMs: number | null;
  memoryUsedKb: number | null;
  /** Wording differs between judge engines; display it as is, don't parse it. */
  message: string | null;
};

/** `GET /submissions/{id}` and the `POST /submissions` response; other viewers get null code and messages and no cases. */
export type SubmissionDetail = SubmissionSummary & {
  code: string | null;
  compileMessage: string | null;
  judgeMessage: string | null;
  judgedAt: string | null;
  cases: SubmissionCase[];
};

export type Language = { code: string; displayName: string };

/** `GET /users/by-id/{id}`; public, so it carries no email or ban state. */
export type UserProfile = {
  id: number;
  username: string;
  nickname: string;
  role: "USER" | "ADMIN";
  createdAt: string;
  /** Distinct problems solved. */
  solvedCount: number;
  /** Published problems only. */
  contributedCount: number;
};
