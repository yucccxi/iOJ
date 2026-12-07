import { useMemo, type ReactNode } from "react";
import type { ProblemDetail } from "@/api/types";
import SampleBox from "@/components/problem/SampleBox";
import SectionTitle from "@/components/problem/SectionTitle";
import Layer from "@/components/ui/Layer";
import Markdown from "@/components/ui/Markdown";
import { useCopy } from "@/i18n";
import { parseMarkdown, parseMarkdownSections } from "@/lib/markdown";
import { localProblemCode } from "@/lib/problem";

function optionalBlocks(source: string | null) {
  return source?.trim() ? parseMarkdown(source) : null;
}

function Section({
  title,
  children,
}: {
  title: ReactNode;
  children: ReactNode;
}) {
  return (
    <section className="flex flex-col gap-3.5">
      <SectionTitle>{title}</SectionTitle>
      {children}
    </section>
  );
}

/** Title, statement sections and samples; optional fields without content are left out. */
export default function ProblemStatement({
  problem,
}: {
  problem: ProblemDetail;
}) {
  const copy = useCopy();
  const parsed = useMemo(
    () => ({
      description: parseMarkdownSections(problem.description),
      inputFormat: optionalBlocks(problem.inputFormat),
      outputFormat: optionalBlocks(problem.outputFormat),
      hint: optionalBlocks(problem.hint),
      explanations: problem.samples.map((sample) =>
        optionalBlocks(sample.explanation),
      ),
    }),
    [problem],
  );

  return (
    <Layer
      as="article"
      className="flex min-w-0 flex-1 flex-col gap-9 px-10 py-8 max-lg:w-full"
    >
      <header className="flex flex-col gap-2.5">
        <h1 className="text-display text-fg">
          <span className="mr-3 text-accent-muted">
            {localProblemCode(problem.id)}
          </span>
          {problem.title}
        </h1>
        <p className="text-meta text-fg-subtle">
          {copy.problem.uploader(problem.authorNickname)}
        </p>
        <div className="h-px bg-line" />
      </header>

      {/* The statement's own # and ## headings become sections; text before them is the description. */}
      {parsed.description.map((section, i) => (
        <Section
          key={i}
          title={
            section.titleHtml === null ? (
              copy.problem.description
            ) : (
              <span dangerouslySetInnerHTML={{ __html: section.titleHtml }} />
            )
          }
        >
          {section.blocks.length > 0 && <Markdown blocks={section.blocks} />}
        </Section>
      ))}

      {parsed.inputFormat && (
        <Section title={copy.problem.inputFormat}>
          <Markdown blocks={parsed.inputFormat} />
        </Section>
      )}
      {parsed.outputFormat && (
        <Section title={copy.problem.outputFormat}>
          <Markdown blocks={parsed.outputFormat} />
        </Section>
      )}

      {problem.samples.map((sample, i) => {
        const explanation = parsed.explanations[i];
        return (
          <Section
            key={sample.ordinal}
            title={copy.problem.sample(sample.ordinal)}
          >
            <div className="flex gap-5 max-sm:flex-col">
              <SampleBox
                label={copy.problem.sampleInput(sample.ordinal)}
                text={sample.input}
              />
              <SampleBox
                label={copy.problem.sampleOutput(sample.ordinal)}
                text={sample.output}
              />
            </div>
            {explanation && (
              <div className="flex flex-col gap-2">
                <span className="text-field text-fg-muted">
                  {copy.problem.sampleExplanation}
                </span>
                <Markdown blocks={explanation} />
              </div>
            )}
          </Section>
        );
      })}

      {parsed.hint && (
        <Section title={copy.problem.hint}>
          <Markdown blocks={parsed.hint} />
        </Section>
      )}
    </Layer>
  );
}
