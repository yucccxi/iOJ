import { LOCAL_SCOPE } from "@/api/catalog";
import type { CatalogItem } from "@/api/types";

/** What the problem page's main panel shows; `submit` puts the submit form in place of the statement. */
export const problemViews = ["statement", "submit"] as const;
export type ProblemView = (typeof problemViews)[number];

/** Uploaded here rather than linked from another platform. */
export function isLocal(item: CatalogItem) {
  return item.scopeName === LOCAL_SCOPE;
}

/**
 * Display ID: `IOJ{id}` for problems uploaded here, the platform's number for external ones.
 * The platform prefix is dropped (`CF_2278G` → `2278G`, `AT_ABC482_G` → `ABC482 G`)
 * because the source column already names the platform.
 */
export function problemCode(item: CatalogItem) {
  if (isLocal(item)) return localProblemCode(item.id);
  if (!item.code) return "—";
  return item.code.replace(/^[A-Z]+_/, "").replaceAll("_", " ");
}

/** Display ID of a problem uploaded here. */
export function localProblemCode(id: number) {
  return `IOJ${id}`;
}

/** Reads "IOJ1001" or "1001" back into a local problem id; null for anything else. */
export function parseLocalProblemCode(text: string) {
  const match = /^(?:IOJ)?(\d+)$/i.exec(text.trim());
  const id = match ? Number(match[1]) : 0;
  return id > 0 && Number.isSafeInteger(id) ? id : null;
}
