import { useQuery } from "@tanstack/react-query";
import { LOCAL_SCOPE, scopesQuery } from "@/api/catalog";
import PlatformMark from "@/components/problems/PlatformMark";
import {
  FilterGroupLabel,
  FilterHeader,
  FilterOption,
  FilterSummary,
} from "@/components/ui/FilterPanel";
import Popover from "@/components/ui/Popover";
import SelectButton from "@/components/ui/SelectButton";
import { useCopy } from "@/i18n";

type SourceFilterProps = {
  /** Selected scope ids. */
  value: number[];
  onChange: (value: number[]) => void;
};

/** The local scope first, then one option per external platform from `/meta/scopes`. */
export default function SourceFilter({ value, onChange }: SourceFilterProps) {
  const copy = useCopy();
  const { data: scopes = [] } = useQuery(scopesQuery);
  const local = scopes.find((scope) => scope.name === LOCAL_SCOPE);
  const external = scopes.filter((scope) => scope !== local);

  const counted =
    value.length > 0
      ? scopes.filter((scope) => value.includes(scope.id))
      : scopes;
  const total = counted.reduce((sum, scope) => sum + scope.problemCount, 0);

  function toggle(id: number) {
    onChange(
      value.includes(id) ? value.filter((v) => v !== id) : [...value, id],
    );
  }

  return (
    <Popover
      label={copy.sourceFilter.label}
      className="flex w-70 flex-col gap-1 p-2"
      trigger={(props) => (
        <SelectButton
          {...props}
          label={copy.sourceFilter.trigger(value.length)}
          active={value.length > 0}
        />
      )}
    >
      <FilterHeader
        title={copy.sourceFilter.title}
        onClear={() => onChange([])}
        className="px-2 pt-1 pb-1.5"
      />

      {local && (
        <>
          <FilterGroupLabel>{copy.sourceFilter.local}</FilterGroupLabel>
          <FilterOption
            checked={value.includes(local.id)}
            onChange={() => toggle(local.id)}
            count={local.problemCount}
          >
            <span
              className="flex size-5 shrink-0 items-center justify-center
                rounded-sm bg-accent text-tag text-accent-on"
            >
              {copy.sourceFilter.localMark}
            </span>
            <span className="truncate text-label text-fg">
              {copy.sourceFilter.localName}
            </span>
          </FilterOption>
        </>
      )}

      <FilterGroupLabel>{copy.sourceFilter.external}</FilterGroupLabel>
      {external.map((scope) => (
        <FilterOption
          key={scope.id}
          checked={value.includes(scope.id)}
          onChange={() => toggle(scope.id)}
          count={scope.problemCount}
        >
          <PlatformMark scopeName={scope.name} className="size-5" />
          <span className="truncate text-label text-fg">{scope.name}</span>
        </FilterOption>
      ))}

      <div className="py-1">
        <div className="h-px bg-line" />
      </div>
      <FilterSummary selected={value.length} total={total} />
    </Popover>
  );
}
