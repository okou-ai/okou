import { visit } from "unist-util-visit";

// Pierre's renderers produce HAST without mounting the interactive web component.
// Keep the library's shadow styles local to the same subtree in light DOM.
export async function renderGitPreview(
  name: string,
  text: string,
  raw: boolean,
) {
  // Bound the number of rows and syntax tokens for large files and patches.
  if (!text || text.split("\n", 5001).length > 5000) {
    return { text };
  }
  const {
    FileRenderer,
    DiffHunksRenderer,
    parsePatchFiles,
    wrapCoreCSS,
    wrapThemeCSS,
  } = await import("@pierre/diffs");

  const theme = { light: "github-light", dark: "github-dark" };
  function styles(themeStyles: string) {
    const core = wrapCoreCSS();
    const light = wrapThemeCSS(themeStyles, "light");
    const dark = wrapThemeCSS(themeStyles, "dark");
    return `@layer git-preview {
      @scope ([data-git-preview]) { ${core} ${light}
        :host {
          --diffs-overflow-override: auto;
          --diffs-font-family: var(--font-family-mono);
          --diffs-font-size: var(--text-xs);
          --diffs-light-bg: var(--color-background);
          --diffs-dark-bg: var(--color-background);
        }
      }
      @scope ([data-theme="dark"] [data-git-preview]) { ${dark} }
    }`.replaceAll(":host", ":scope");
  }

  if (raw) {
    const renderer = new FileRenderer({
      disableFileHeader: true,
      theme,
      overflow: "wrap",
    });
    const result = await renderer.asyncRender({ name, contents: text });
    return {
      tree: renderer.renderFullAST(result),
      css: styles(result.themeStyles),
    };
  }

  const diff = parsePatchFiles(text)[0]?.files[0];
  if (!diff?.hunks.length) {
    // Mode-only changes and binary notices have no lines to highlight.
    return { text };
  }
  const renderer = new DiffHunksRenderer({
    disableFileHeader: true,
    theme,
    diffStyle: "unified",
    diffIndicators: "classic",
    hunkSeparators: "metadata",
    overflow: "scroll",
  });
  const result = await renderer.asyncRender(diff);
  const tree = renderer.renderFullAST(result);
  // Pierre emits the HTML string "false", which React treats as truthy.
  visit(tree, "element", (node) => {
    if (node.properties.contenteditable === "false") {
      node.properties.contenteditable = false;
    }
  });
  return {
    tree,
    css: styles(result.themeStyles),
  };
}
