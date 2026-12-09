import { useEffect, useState } from "react";
import { ArrowUp } from "lucide-react";
import { useCopy } from "@/i18n";

/** Round button fixed to the bottom-right corner; appears after one screen of scrolling. */
export default function ScrollToTopButton() {
  const copy = useCopy();
  const [shown, setShown] = useState(false);

  useEffect(() => {
    function update() {
      setShown(window.scrollY > window.innerHeight / 2);
    }
    update();
    window.addEventListener("scroll", update, { passive: true });
    return () => window.removeEventListener("scroll", update);
  }, []);

  function scrollToTop() {
    const reduceMotion = window.matchMedia(
      "(prefers-reduced-motion: reduce)",
    ).matches;
    window.scrollTo({ top: 0, behavior: reduceMotion ? "auto" : "smooth" });
  }

  return (
    // visibility changes at the end of the fade, so the hidden button also leaves the tab order.
    <button
      type="button"
      onClick={scrollToTop}
      aria-label={copy.nav.backToTop}
      title={copy.nav.backToTop}
      className={`fixed right-8 bottom-8 z-10 flex size-10 items-center
        justify-center rounded-full border border-line-popover bg-popover
        text-fg-muted shadow-popover transition-[opacity,visibility]
        duration-200 hover:text-fg motion-reduce:transition-none
        glass:backdrop-blur-layer
        ${shown ? "visible opacity-100" : "invisible opacity-0"}`}
    >
      <ArrowUp />
    </button>
  );
}
