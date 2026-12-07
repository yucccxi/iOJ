type AcceptanceCountsProps = { accepted: number; submitted: number };

/** Tooltip label for an acceptance bar; the parent sets the mono font. */
export default function AcceptanceCounts({
  accepted,
  submitted,
}: AcceptanceCountsProps) {
  return (
    <>
      {/* A full space is a whole mono cell; 2px either side keeps the pair together. */}
      {accepted}
      <span className="mx-0.5">/</span>
      {submitted}
    </>
  );
}
