import { useState, type HTMLAttributes } from "react";
import { X } from "lucide-react";
import { useCopy } from "@/i18n";

type FilterFieldProps = {
  label: string;
  /** Text of the applied filter; undefined shows the input instead. */
  value: string | undefined;
  placeholder: string;
  inputMode?: HTMLAttributes<HTMLInputElement>["inputMode"];
  /** Applies the trimmed text; returns an error message to keep the input open, or null. */
  onApply: (text: string) => string | null;
  onClear: () => void;
};

/** Labelled filter that takes typed text, then shows the applied value with a clear button. */
export default function FilterField({
  label,
  value,
  placeholder,
  inputMode,
  onApply,
  onClear,
}: FilterFieldProps) {
  const copy = useCopy();
  const [draft, setDraft] = useState("");
  const [error, setError] = useState<string | null>(null);
  // Set by the clear button and spent on the next focus, so the input does not grab focus on
  // page load or when the value is removed some other way (reset, back navigation).
  const [refocus, setRefocus] = useState(false);

  function apply() {
    const text = draft.trim();
    if (text === "") return;
    const message = onApply(text);
    if (message === null) setDraft("");
    setError(message);
  }

  return (
    <div
      className={`flex h-9 w-55 shrink-0 items-center gap-2 rounded-control
        border bg-surface pr-0.5 pl-3 ${
          error !== null
            ? "border-status-wa"
            : `border-line focus-within:border-accent focus-within:ring-3
              focus-within:ring-accent-ring`
        }`}
    >
      <span className="shrink-0 text-meta text-fg-subtle">{label}</span>
      <span aria-hidden="true" className="h-3.5 w-px shrink-0 bg-line" />
      {value === undefined ? (
        <input
          type="text"
          value={draft}
          inputMode={inputMode}
          autoFocus={refocus}
          onFocus={() => setRefocus(false)}
          aria-label={label}
          aria-invalid={error !== null || undefined}
          title={error ?? undefined}
          placeholder={placeholder}
          onChange={(event) => {
            setDraft(event.target.value);
            setError(null);
          }}
          onKeyDown={(event) => {
            if (event.key === "Enter") apply();
          }}
          onBlur={apply}
          className="h-full min-w-0 flex-1 bg-transparent pr-2.5 text-label
            text-fg outline-none placeholder:font-normal
            placeholder:text-fg-subtle"
        />
      ) : (
        <>
          <span className="min-w-0 flex-1 truncate text-label text-fg">
            {value}
          </span>
          <button
            type="button"
            aria-label={copy.submissions.clear(label)}
            onClick={() => {
              setRefocus(true);
              onClear();
            }}
            className="flex aspect-square h-full shrink-0 items-center
              justify-center rounded-sm text-fg-subtle hover:text-fg"
          >
            <X size={14} />
          </button>
        </>
      )}
    </div>
  );
}
