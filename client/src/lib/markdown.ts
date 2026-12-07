import DOMPurify from "dompurify";
import { Marked, type Token } from "marked";
import markedKatex from "marked-katex-extension";

// nonStandard accepts `$a$` written right next to CJK text, which statements do all the time.
const marked = new Marked(
  markedKatex({ throwOnError: false, nonStandard: true }),
);

DOMPurify.addHook("afterSanitizeAttributes", (node) => {
  if (
    node instanceof HTMLAnchorElement &&
    node.hasAttribute("href") &&
    node.host !== window.location.host
  ) {
    node.target = "_blank";
    node.rel = "noopener noreferrer";
  }
});

function sanitize(html: string) {
  // KaTeX keeps the TeX source in these MathML tags, which DOMPurify drops by default.
  return DOMPurify.sanitize(html, { ADD_TAGS: ["semantics", "annotation"] });
}

export type MarkdownBlock =
  | { kind: "html"; html: string }
  /** A top-level fenced block, rendered by `CodeBlock`; `language` may be "". */
  | { kind: "code"; code: string; language: string };

export type MarkdownSection = {
  /** Sanitized inline HTML; null for the text before the first heading. */
  titleHtml: string | null;
  blocks: MarkdownBlock[];
};

function toBlocks(tokens: Token[]): MarkdownBlock[] {
  const blocks: MarkdownBlock[] = [];
  let pending: Token[] = [];
  const flush = () => {
    const html = sanitize(marked.parser(pending));
    if (html.trim() !== "") blocks.push({ kind: "html", html });
    pending = [];
  };
  for (const token of tokens) {
    if (token.type === "code") {
      flush();
      blocks.push({
        kind: "code",
        code: token.text,
        language: token.lang?.split(/\s/)[0] ?? "",
      });
    } else {
      pending.push(token);
    }
  }
  flush();
  return blocks;
}

/** Sanitized blocks of one Markdown field; headings stay inside the HTML. */
export function parseMarkdown(source: string): MarkdownBlock[] {
  return toBlocks(marked.lexer(source));
}

/** Splits at `#` and `##` headings, so a statement's own headings become page sections. */
export function parseMarkdownSections(source: string): MarkdownSection[] {
  const sections: { titleHtml: string | null; tokens: Token[] }[] = [
    { titleHtml: null, tokens: [] },
  ];
  for (const token of marked.lexer(source)) {
    if (token.type === "heading" && token.depth <= 2) {
      const titleHtml = sanitize(
        marked.parseInline(token.text, { async: false }),
      );
      sections.push({ titleHtml, tokens: [] });
    } else {
      sections[sections.length - 1].tokens.push(token);
    }
  }
  return sections
    .map(({ titleHtml, tokens }) => ({ titleHtml, blocks: toBlocks(tokens) }))
    .filter(({ titleHtml, blocks }) => titleHtml !== null || blocks.length > 0);
}
