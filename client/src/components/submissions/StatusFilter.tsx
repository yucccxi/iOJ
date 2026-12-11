import { Check } from "lucide-react";
import { submissionStatuses, type SubmissionStatus } from "@/api/types";
import Popover from "@/components/ui/Popover";
import SelectButton from "@/components/ui/SelectButton";
import StatusBadge from "@/components/ui/StatusBadge";
import { useCopy } from "@/i18n";

type StatusFilterProps = {
  value: SubmissionStatus | undefined;
  onChange: (status: SubmissionStatus | undefined) => void;
};

const itemClass =
  "flex items-center gap-2.5 rounded-control px-2.5 py-2 text-left text-label hover:bg-hover";

/** Single choice: the API filters by one verdict at a time. */
export default function StatusFilter({ value, onChange }: StatusFilterProps) {
  const copy = useCopy();
  return (
    <Popover
      label={copy.submissions.status}
      role="menu"
      className="flex w-50 flex-col gap-0.5 p-1.5"
      trigger={(props) => (
        <SelectButton
          {...props}
          label={
            value === undefined
              ? copy.submissions.status
              : copy.submissionStatus[value]
          }
          active={value !== undefined}
        />
      )}
    >
      {(close) => (
        <>
          <button
            type="button"
            role="menuitemradio"
            aria-checked={value === undefined}
            onClick={() => {
              onChange(undefined);
              close();
            }}
            className={`${itemClass} ${
              value === undefined ? "text-accent-strong" : "text-fg"
            }`}
          >
            <span className="flex-1">{copy.submissions.allStatuses}</span>
            {value === undefined && <Check size={14} />}
          </button>
          <div className="p-1">
            <div className="h-px bg-line" />
          </div>
          {submissionStatuses.map((status) => (
            <button
              key={status}
              type="button"
              role="menuitemradio"
              aria-checked={status === value}
              onClick={() => {
                onChange(status);
                close();
              }}
              className={`${itemClass} ${
                status === value ? "text-accent-strong" : "text-fg"
              }`}
            >
              <StatusBadge status={status} still />
              <span className="flex-1">{copy.submissionStatus[status]}</span>
              {status === value && <Check size={14} />}
            </button>
          ))}
        </>
      )}
    </Popover>
  );
}
