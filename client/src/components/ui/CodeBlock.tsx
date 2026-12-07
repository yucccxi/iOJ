import { useMemo } from "react";
import CopyButton from "@/components/ui/CopyButton";
import { highlightCode } from "@/lib/highlight";

type CodeBlockProps = {
  code: string;
  /** A highlight.js name or alias; unknown ones show as plain text under their raw name. */
  language: string;
};

export default function CodeBlock({ code, language }: CodeBlockProps) {
  const highlighted = useMemo(
    () => highlightCode(code, language),
    [code, language],
  );

  return (
    <figure
      className="overflow-hidden rounded-tile bg-code ring-1 ring-line
        ring-inset"
    >
      <figcaption
        className="flex items-center justify-between border-b border-line px-4
          py-2.5"
      >
        <span className="font-mono text-mono-label text-fg-muted">
          {highlighted?.name ?? language}
        </span>
        <CopyButton text={code} />
      </figcaption>
      <pre
        className="overflow-x-auto px-4 py-3.5 font-mono text-code-block
          text-fg"
      >
        {highlighted ? (
          <code dangerouslySetInnerHTML={{ __html: highlighted.html }} />
        ) : (
          <code>{code}</code>
        )}
      </pre>
    </figure>
  );
}
