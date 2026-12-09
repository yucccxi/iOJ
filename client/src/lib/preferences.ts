import { useSyncExternalStore } from "react";

const HIDE_TAGS_KEY = "ioj-hide-tags";
const listeners = new Set<() => void>();
let hideTags = readHideTags();

function readHideTags(): boolean {
  try {
    return localStorage.getItem(HIDE_TAGS_KEY) === "true";
  } catch {
    return false;
  }
}

export function getHideTags(): boolean {
  return hideTags;
}

/** Applies to every problem page, so someone avoiding hints doesn't re-hide them per problem. */
export function setHideTags(hide: boolean): void {
  hideTags = hide;
  try {
    if (hide) localStorage.setItem(HIDE_TAGS_KEY, "true");
    else localStorage.removeItem(HIDE_TAGS_KEY);
  } catch {
    // Storage can be unavailable in private or restricted contexts.
  }
  for (const listener of listeners) listener();
}

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
  };
}

/** Whether problem tags are hidden; re-renders the caller when it changes. */
export function useHideTags(): boolean {
  return useSyncExternalStore(subscribe, getHideTags, getHideTags);
}

const CODE_LANGUAGE_KEY = "ioj-code-language";

/** The `Language.code` last picked on the submit form; the server may have turned it off since. */
export function getCodeLanguage(): string | null {
  try {
    return localStorage.getItem(CODE_LANGUAGE_KEY);
  } catch {
    return null;
  }
}

export function setCodeLanguage(code: string): void {
  try {
    localStorage.setItem(CODE_LANGUAGE_KEY, code);
  } catch {
    // Storage can be unavailable in private or restricted contexts.
  }
}
