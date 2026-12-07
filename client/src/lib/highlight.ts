import hljs from "highlight.js/lib/core";
import c from "highlight.js/lib/languages/c";
import cpp from "highlight.js/lib/languages/cpp";
import java from "highlight.js/lib/languages/java";
import python from "highlight.js/lib/languages/python";

hljs.registerLanguage("c", c);
hljs.registerLanguage("cpp", cpp);
hljs.registerLanguage("java", java);
hljs.registerLanguage("python", python);
// The judge's code for Python, so submissions can pass `language` straight through.
hljs.registerAliases(["python3"], { languageName: "python" });

/**
 * Highlighted HTML (escaped by highlight.js) and the language's display name,
 * or null when `language` isn't registered. Case-insensitive.
 */
export function highlightCode(code: string, language: string) {
  const grammar = hljs.getLanguage(language);
  if (!grammar) return null;
  const { value } = hljs.highlight(code, { language, ignoreIllegals: true });
  return { html: value, name: grammar.name ?? language };
}
