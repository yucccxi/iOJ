import type { Difficulty } from "@/api/types";
import { useCopy } from "@/i18n";

const levelClasses: Record<Difficulty, string> = {
  EASY: "bg-difficulty-easy-bg text-difficulty-easy",
  MEDIUM: "bg-difficulty-medium-bg text-difficulty-medium",
  HARD: "bg-difficulty-hard-bg text-difficulty-hard",
  UNKNOWN: "bg-difficulty-unknown-bg text-difficulty-unknown",
};

export default function DifficultyBadge({ level }: { level: Difficulty }) {
  const copy = useCopy();
  return (
    <span
      className={`shrink-0 rounded-full px-2 py-px text-tag whitespace-nowrap
        ${levelClasses[level]}`}
    >
      {copy.difficulty[level]}
    </span>
  );
}
