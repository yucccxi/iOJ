import { Eye, EyeOff } from "lucide-react";
import type { TagRef } from "@/api/types";
import Card from "@/components/ui/Card";
import Tag from "@/components/ui/Tag";
import { useCopy } from "@/i18n";
import { setHideTags, useHideTags } from "@/lib/preferences";

export default function ProblemTagsCard({ tags }: { tags: TagRef[] }) {
  const copy = useCopy();
  const hidden = useHideTags();
  const toggleLabel = hidden ? copy.problem.showTags : copy.problem.hideTags;
  const ToggleIcon = hidden ? Eye : EyeOff;

  return (
    <Card
      title={copy.problem.tags}
      action={
        tags.length > 0 && (
          <button
            type="button"
            onClick={() => setHideTags(!hidden)}
            aria-label={toggleLabel}
            title={toggleLabel}
            className="flex size-7 items-center justify-center rounded-control
              text-fg-subtle hover:bg-hover hover:text-fg-muted"
          >
            <ToggleIcon />
          </button>
        )
      }
    >
      {tags.length === 0 || hidden ? (
        <p className="text-meta text-fg-subtle">
          {tags.length === 0 ? copy.problem.noTags : copy.problem.tagsHidden}
        </p>
      ) : (
        <div className="flex flex-wrap gap-2">
          {tags.map((tag) => (
            <Tag key={tag.id} label={tag.name} />
          ))}
        </div>
      )}
    </Card>
  );
}
