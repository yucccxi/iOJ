import CodeBlock from "@/components/ui/CodeBlock";
import type { MarkdownBlock } from "@/lib/markdown";

/** Renders blocks from `parseMarkdown`, whose HTML is already sanitized. */
export default function Markdown({ blocks }: { blocks: MarkdownBlock[] }) {
  return (
    <div className="markdown flex flex-col gap-3.5">
      {blocks.map((block, i) =>
        block.kind === "code" ? (
          <CodeBlock key={i} code={block.code} language={block.language} />
        ) : (
          // `contents` lets each paragraph or list take the container's gap as its own.
          <div
            key={i}
            className="contents"
            dangerouslySetInnerHTML={{ __html: block.html }}
          />
        ),
      )}
    </div>
  );
}
