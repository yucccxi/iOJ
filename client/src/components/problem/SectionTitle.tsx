import type { ReactNode } from "react";

export default function SectionTitle({ children }: { children: ReactNode }) {
  return (
    <h2 className="flex items-center gap-2.5 text-section text-fg">
      <span
        aria-hidden="true"
        className="h-4.5 w-1 shrink-0 rounded-xs bg-accent"
      />
      {children}
    </h2>
  );
}
