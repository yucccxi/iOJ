import { ArrowUpDown, Check } from "lucide-react";
import { catalogSorts, type CatalogSort, type SortOrder } from "@/api/catalog";
import Popover from "@/components/ui/Popover";
import Segmented from "@/components/ui/Segmented";
import { useCopy } from "@/i18n";

const orders: SortOrder[] = ["DESC", "ASC"];

type SortMenuProps = {
  sort: CatalogSort;
  order: SortOrder;
  onChange: (change: { sort?: CatalogSort; order?: SortOrder }) => void;
  /** Ratings are only comparable within one scope, so RATING needs exactly one selected. */
  ratingAllowed: boolean;
};

/** Stays open after a pick so the order can be changed in the same visit. */
export default function SortMenu({
  sort,
  order,
  onChange,
  ratingAllowed,
}: SortMenuProps) {
  const copy = useCopy();
  const active = sort !== "DEFAULT" || order !== "DESC";
  return (
    <Popover
      label={copy.sortMenu.label}
      align="end"
      className="flex w-50 flex-col gap-0.5 p-1.5"
      trigger={(props) => (
        <button
          {...props}
          type="button"
          aria-label={copy.sortMenu.label}
          className={`flex size-9 shrink-0 items-center justify-center
          rounded-control border ${
            active
              ? "border-accent bg-accent-subtle text-accent-strong"
              : "border-line bg-surface text-fg-muted hover:bg-hover"
          }`}
        >
          <ArrowUpDown />
        </button>
      )}
    >
      <p className="pt-1.5 pb-0.5 pl-2.5 text-caption text-fg-subtle">
        {copy.sortMenu.sortBy}
      </p>
      {catalogSorts.map((value) => {
        const selected = value === sort;
        const disabled = value === "RATING" && !ratingAllowed;
        return (
          <button
            key={value}
            type="button"
            aria-pressed={selected}
            disabled={disabled}
            title={disabled ? copy.sortMenu.ratingDisabled : undefined}
            onClick={() => onChange({ sort: value })}
            className={`flex items-center gap-2.5 rounded-control px-2.5 py-2
            text-left text-label enabled:hover:bg-hover
            disabled:cursor-not-allowed disabled:text-fg-subtle ${
              selected ? "text-accent-strong" : "text-fg"
            }`}
          >
            <span className="flex-1">{copy.sortMenu.sorts[value]}</span>
            {selected && <Check size={14} />}
          </button>
        );
      })}
      <div className="p-1">
        <div className="h-px bg-line" />
      </div>
      <div className="flex items-center justify-between px-2.5 py-1.5">
        <span className="text-caption text-fg-muted">
          {copy.sortMenu.order}
        </span>
        <Segmented
          options={orders.map((value) => ({
            value,
            label: copy.sortMenu.orders[value],
          }))}
          value={order}
          onChange={(next) => onChange({ order: next })}
          label={copy.sortMenu.order}
        />
      </div>
    </Popover>
  );
}
