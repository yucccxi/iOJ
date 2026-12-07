import type { ReactNode } from "react";

type LayerProps = {
  as?: "section" | "article" | "div";
  className?: string;
  children?: ReactNode;
};

/** The raised panel behind cards and page bodies; padding and layout come from `className`. */
export default function Layer({
  as: Tag = "section",
  className = "",
  children,
}: LayerProps) {
  return (
    <Tag
      className={`rounded-layer bg-layer shadow-layer ring-1 ring-line-glass
        ring-inset glass:backdrop-blur-layer ${className}`}
    >
      {children}
    </Tag>
  );
}
