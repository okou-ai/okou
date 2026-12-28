// @vitest-environment-options {"url":"https://app.okou.ai/","settings":{"disableIframePageLoading":true,"disableCSSFileLoading":true,"handleDisabledFileLoadingAsSuccess":true}}
import { expect, test, vi } from "vitest";
import type { DesktopMenu } from "../../../lib/desktop-menu.ts";
import { desktop } from "./desktop-chat-test-helpers.ts";
import { waitFor, screen, fireEvent } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { click } from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import { conversation, assistantRow } from "./attachment-preview-boundaries.ts";
import { findAction } from "./connector-integrations-test-helpers.ts";
import { createDeferredPromise } from "../../../signals/utils.ts";
import { pdfServices, readSavedPdf } from "./message-export-boundaries.ts";
const context = testContext();

async function downloadLink() {
  return await waitFor(() => {
    const link = document.querySelector(
      'a[aria-label="Download PDF"][download][href]',
    );
    if (!(link instanceof HTMLAnchorElement)) {
      throw new Error("Waiting for the native PDF download");
    }
    return link;
  });
}

async function exportMessage(body: string, name = "Field-notes") {
  const browser = pdfServices(context, name);
  await conversation(context, { chatEvents: [assistantRow(body)] });
  click(await findAction("button", "Generate PDF"));
  const link = await downloadLink();
  const blob = browser.blobForUrl(link.href);
  if (!blob) {
    throw new Error("The download link has no PDF");
  }
  return { link, pages: await readSavedPdf(blob) };
}

test("Message PDF exports include numbered footnotes and their definitions", async () => {
  const { pages } = await exportMessage(
    "The sample[^sample] is ready.\n\n[^sample]: Verified sample definition.",
  );
  const text = pages
    .map((page) => {
      return page.text;
    })
    .join("")
    .replace(/\s/gu, "");
  expect(text).toContain("Thesample1isready.");
  expect(text).toContain("Verifiedsampledefinition.");
});

test("Mac Export as PDF generates and saves the selected reply in one action", async () => {
  const rendering = context.mocks.deferred<void>();
  const browser = pdfServices(context, "Launch-plan", rendering.promise);
  const answer = "Field launch checklist";
  const show = vi.fn<DesktopMenu>().mockResolvedValue(undefined);
  desktop(undefined, show);
  await conversation(context, { chatEvents: [assistantRow(answer)] });
  const reply = await screen.findByText(answer);
  show.mockResolvedValueOnce({ action: "exportPDF" });
  fireEvent.contextMenu(reply);
  await expect(
    findAction("button", "Generating PDF…"),
  ).resolves.toHaveAccessibleName("Generating PDF…");
  expect(browser.downloads).toHaveLength(0);
  rendering.resolve();
  await waitFor(() => {
    expect(browser.downloads).toHaveLength(1);
  });
  const [saved] = browser.downloads;
  expect(saved?.filename).toBe("Launch-plan.pdf");
  expect((await readSavedPdf(saved!.blob!))[0]!.text).toContain(answer);
});

test("Mac export saves once without waiting for a suggested PDF name", async () => {
  const naming = createDeferredPromise<string>(context.signal);
  const browser = pdfServices(context, naming.promise);
  const show = vi.fn<DesktopMenu>().mockResolvedValue({ action: "exportPDF" });
  desktop(undefined, show);
  await conversation(context, {
    chatEvents: [assistantRow("Northern camp dispatch")],
  });
  fireEvent.contextMenu(await screen.findByText("Northern camp dispatch"));
  const link = await downloadLink();
  expect(browser.downloads).toHaveLength(1);
  expect(browser.downloads[0]?.filename).toBe("okou-message.pdf");
  naming.resolve("Dispatch");
  await waitFor(() => {
    expect(link.download).toBe("Dispatch.pdf");
  });
  expect(browser.downloads).toHaveLength(1);
});

test("chat-message-pdf-001 Enter generates a focused native link that survives two downloads until navigation", async () => {
  const rendering = context.mocks.deferred<void>();
  const browser = pdfServices(context, "Launch-plan", rendering.promise);
  await conversation(context, {
    chatEvents: [assistantRow("Field launch checklist")],
  });
  const generate = await findAction("button", "Generate PDF");
  generate.focus();
  await userEvent.setup({ delay: null }).keyboard("{Enter}");
  await expect(
    findAction("button", "Generating PDF…"),
  ).resolves.toHaveAccessibleName("Generating PDF…");
  rendering.resolve();
  const link = await downloadLink();
  expect(link).toHaveFocus();
  expect(link.download).toBe("Launch-plan.pdf");
  const url = link.href;
  link.click();
  link.click();
  expect(
    browser.downloads.map((file) => {
      return [file.url, file.filename];
    }),
  ).toStrictEqual([
    [url, "Launch-plan.pdf"],
    [url, "Launch-plan.pdf"],
  ]);
  const [first, second] = browser.downloads;
  const firstBytes = new Uint8Array(await first!.blob!.arrayBuffer());
  expect(firstBytes).toStrictEqual(
    new Uint8Array(await second!.blob!.arrayBuffer()),
  );
  expect((await readSavedPdf(first!.blob!))[0]!.text).toContain(
    "Field launch checklist",
  );
  click(await findAction("link", "Artifacts"));
  await waitFor(() => {
    return expect(browser.revokedUrls).toContain(url);
  });
  expect(location.pathname).toBe("/artifacts");
  expect(browser.blobForUrl(url)).toBeNull();
});
test("a rendered PDF downloads while its suggested name is still pending", async () => {
  const naming = createDeferredPromise<string>(context.signal);
  const browser = pdfServices(context, naming.promise);
  await conversation(context, {
    chatEvents: [assistantRow("Northern camp dispatch")],
  });
  click(await findAction("button", "Generate PDF"));
  const link = await downloadLink();
  link.click();
  expect(browser.downloads[0]?.filename).toBe("okou-message.pdf");
  naming.resolve("Dispatch");
  await waitFor(() => {
    expect(link.download).toBe("Dispatch.pdf");
  });
  expect(link.href).toBe(browser.downloads[0]?.url);
});

test("a failed naming request leaves the local PDF available to download", async () => {
  const browser = pdfServices(context, null);
  await conversation(context, {
    chatEvents: [assistantRow("Local notes")],
  });
  click(await findAction("button", "Generate PDF"));
  const link = await downloadLink();
  link.click();
  expect(browser.downloads[0]?.filename).toBe("okou-message.pdf");
});

test("chat-message-pdf-002 an empty naming response preserves the exported message under the default name", async () => {
  const { link, pages } = await exportMessage(
    "Final dispatch to the northern camp",
    "",
  );
  expect(link.download).toBe("okou-message.pdf");
  expect(pages[0]!.text).toContain("Final dispatch to the northern camp");
});
test("chat-message-pdf-008 the exported font faces preserve Chinese emphasis and literal unmatched markers", async () => {
  const { pages } = await exportMessage(
    "Ordinary text. **重点** and *说明* then ***中文***.\n\nUnpaired **marker",
  );
  const items = pages.flatMap((page) => {
    return page.items;
  });
  for (const [word, style] of [
    ["Ordinary text.", "Regular"],
    ["重点", "Bold"],
    ["说明", "Italic"],
    ["中文", "BoldItalic"],
  ] as const) {
    expect(
      items.find((item) => {
        return item.text.includes(word);
      })?.font,
    ).toMatch(new RegExp(style + "$"));
  }
  expect(pages[0]!.text).toContain("**marker");
  expect(pages[0]!.text.replace("**marker", "")).not.toContain("*");
});
test("Unicode chemistry subscripts and exponents remain readable and copyable in every font face", async () => {
  const { pages } = await exportMessage(
    "# CHD₃ reaction\n\n" +
      "- **H abstraction:** F + CHD₃ → HF + CD₃\n" +
      "- **D abstraction:** F + CHD₃ → DF + CHD₂\n\n" +
      "ν₁ = 1; C₁₂H₂₂O₁₁; mol⁻¹; x²; y³; ⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁼⁽⁾; ₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₒₓₔₕₖₗₘₙₚₛₜ\n\n" +
      "**CHD₃** *CHD₃* ***CHD₃***\n\n" +
      "[CHD₃](https://example.test/chemistry) and `mol⁻¹`\n\n" +
      "中文 😀 🔬 1️⃣\n\n" +
      "| Molecule | State |\n|---|---|\n| CHD₃ | ν₁ = 1 |",
  );
  const items = pages.flatMap((page) => {
    return page.items;
  });
  const text = pages
    .map((page) => {
      return page.text;
    })
    .join("")
    .replace(/\s/gu, "");
  for (const formula of [
    "F+CHD₃→HF+CD₃",
    "F+CHD₃→DF+CHD₂",
    "ν₁=1",
    "C₁₂H₂₂O₁₁",
    "mol⁻¹",
    "x²",
    "y³",
    "中文😀🔬1️⃣",
    "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁼⁽⁾",
    "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₒₓₔₕₖₗₘₙₚₛₜ",
  ]) {
    expect(text).toContain(formula);
  }
  for (const style of ["Regular", "Bold", "Italic", "BoldItalic"]) {
    expect(
      items.some((item) => {
        return item.text.includes("₃") && item.font.endsWith(`Unicode${style}`);
      }),
    ).toBeTruthy();
  }
});

test("chat-message-pdf-009 prose around whitespace-only emphasis survives export", async () => {
  const { pages } = await exportMessage("Before **  ** Between *   * After");
  expect(pages[0]!.text).toMatch(/Before.*Between.*After/u);
});
test("chat-message-pdf-010 long cells and merged headers preserve text within both page margins", async () => {
  const { pages } = await exportMessage(
    "| Region | Notes | Boundary |\n|---|---|---|\n| North | " +
      "Trade winds and tidal records ".repeat(18) +
      ' | RIGHTEDGE |\n\n<table><tr><th colspan="2">Merged group</th><th>Last column</th></tr><tr><td colspan="2">Combined observations</td><td>Final note</td></tr></table>',
  );
  const text = pages
    .map((page) => {
      return page.text;
    })
    .join(" ");
  for (const word of [
    "RIGHTEDGE",
    "Last column",
    "Merged group",
    "Combined observations",
    "Final note",
  ]) {
    expect(text).toContain(word);
  }
  for (const page of pages) {
    for (const item of page.items) {
      expect(item.x).toBeGreaterThanOrEqual(47);
      expect(item.x + item.width).toBeLessThanOrEqual(page.width - 47);
    }
  }
});
test("chat-message-pdf-012 one tall row spans pages without losing or duplicating any line", async () => {
  const lines = Array.from({ length: 75 }, (_, i) => {
    return "Marker" + String(i + 1).padStart(2, "0");
  });
  const { pages } = await exportMessage(
    "<table><tr><th>Observations</th></tr><tr><td>" +
      lines.join("<br>") +
      "</td></tr></table>\n\nEnd of survey",
  );
  expect(pages.length).toBeGreaterThan(1);
  expect(
    pages.flatMap((page) => {
      return page.text.match(/Marker\d\d/gu) ?? [];
    }),
  ).toStrictEqual(lines);
  expect(pages.at(-1)!.text).toContain("End of survey");
});
test("chat-message-pdf-013 short rows keep their identifiers, descriptions, details and statuses together", async () => {
  const rows = Array.from({ length: 42 }, (_, i) => {
    return String(i + 1).padStart(2, "0");
  });
  const body = [
    "| ID | Description | Detail | Status |",
    "|---|---|---|---|",
    ...rows.map((n) => {
      return "| Field" + n + " | 中文说明 | Detail" + n + " | Open" + n + " |";
    }),
  ].join("\n");
  const { pages } = await exportMessage(body);
  expect(pages.length).toBeGreaterThan(1);
  for (const n of rows) {
    const containing = pages.filter((page) => {
      return page.text.includes("Field" + n);
    });
    expect(containing).toHaveLength(1);
    const text = containing[0]!.text;
    expect(text).toContain("中文说明");
    expect(text).toContain("Detail" + n);
    expect(text).toContain("Open" + n);
  }
});
