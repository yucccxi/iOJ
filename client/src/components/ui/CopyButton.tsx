import { useEffect, useState } from "react";
import { Check, Copy } from "lucide-react";
import { useCopy } from "@/i18n";
import { copyText } from "@/lib/clipboard";

const FEEDBACK_MS = 1500;

/** Small "Copy" text button; reads "Copied" for a moment after it succeeds. */
export default function CopyButton({ text }: { text: string }) {
  const copy = useCopy();
  const [copied, setCopied] = useState(false);

  useEffect(() => {
    if (!copied) return;
    const timer = setTimeout(() => setCopied(false), FEEDBACK_MS);
    return () => clearTimeout(timer);
  }, [copied]);

  const Icon = copied ? Check : Copy;
  return (
    <button
      type="button"
      onClick={() => void copyText(text).then(() => setCopied(true))}
      className="flex items-center gap-1 text-caption text-fg-subtle
        hover:text-fg-muted"
    >
      <Icon size={14} />
      {copied ? copy.clipboard.copied : copy.clipboard.copy}
    </button>
  );
}
