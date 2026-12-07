import CopyButton from "@/components/ui/CopyButton";

type SampleBoxProps = { label: string; text: string };

/** Copies `text` as given, trailing newline included. */
export default function SampleBox({ label, text }: SampleBoxProps) {
  return (
    <div className="flex min-w-0 flex-1 flex-col gap-2">
      <div className="flex items-center justify-between">
        <span className="text-field text-fg-muted">{label}</span>
        <CopyButton text={text} />
      </div>
      {/* min-h keeps an empty sample one line tall. */}
      <pre
        className="min-h-12.5 overflow-x-auto rounded-tile bg-code px-4 py-3.5
          font-mono text-code-sample text-fg"
      >
        {text}
      </pre>
    </div>
  );
}
