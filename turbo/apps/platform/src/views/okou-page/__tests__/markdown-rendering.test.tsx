import { fireEvent, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { expect, test } from "vitest";
import {
  getAction,
  findAction,
} from "./connector-integrations-test-helpers.ts";
import {
  setupPage,
  click,
  queryAllByRoleFast,
} from "../../../__tests__/page-helper.ts";
import { testContext } from "../../../signals/__tests__/test-helpers.ts";
import {
  completedMarkdownReply,
  createMarkdownChatFixture,
} from "./markdown-page-test-helpers.ts";

const context = testContext();

function read(markdown: string) {
  return setupPage({
    context,
    path: completedMarkdownReply(context, markdown),
  });
}

test("markdown-content-001 a quoted instruction preserves its literal markup", async () => {
  await read("> Before signing, inspect <widget>carefully</widget>.");
  const quote = await screen.findByText(/Before signing, inspect/, {
    selector: "blockquote p",
  });
  expect(quote).toBeVisible();
  expect(quote.textContent).toBe(
    "Before signing, inspect <widget>carefully</widget>.",
  );
});

test("Markdown shows raw embeds as text and keeps surrounding formatting", async () => {
  await read(
    '<iframe></iframe>\n\n<strong srcdoc="draft">Summary</strong> <embed>',
  );
  const label = await screen.findByText("Summary", { selector: "strong" });
  const reply = label.closest('[data-role="assistant"]')!;
  expect(reply.querySelector("iframe, embed")).toBeNull();
  expect(label).not.toHaveAttribute("srcdoc");
  expect(reply).toHaveTextContent("<iframe> Summary <embed>");
});

test("Markdown keeps task boxes disabled and shows form controls as text", async () => {
  await read(
    [
      "- [ ] Pending",
      "",
      '<input type="checkbox"><input disabled type="text">',
      "",
      "<dialog>Review</dialog>",
      "",
      "<textarea>Draft</textarea>",
      "",
      "<menu>Actions</menu>",
    ].join("\n"),
  );
  const task = await screen.findByText("Pending", { selector: "li" });
  const reply = task.closest('[data-role="assistant"]')!;
  expect(task.querySelector('input[type="checkbox"]')).toBeDisabled();
  expect(reply.querySelectorAll("input")).toHaveLength(1);
  expect(reply.querySelector("dialog, textarea, menu")).toBeNull();
  expect(reply).toHaveTextContent("<textarea>Draft</textarea>");
});

test("Markdown keeps ordinary destinations and strips unsupported URLs and event attributes", async () => {
  await read(
    [
      '<a href="javascript:" onclick="">Example</a>',
      "[Notes](data:text/plain,notes)",
      '<a href="/reports?view=full&amp;page=2" onfocus="">Report</a>',
      "[Call](tel:+15550100)",
    ].join("\n\n"),
  );
  const report = await findAction("link", "Report");
  expect(report).toHaveAttribute("href", "/reports?view=full&page=2");
  expect(report).not.toHaveAttribute("onfocus");
  expect(getAction("link", "Call")).toHaveAttribute("href", "tel:+15550100");
  expect(screen.getByText("Example")).not.toHaveAttribute("href");
  expect(screen.getByText("Notes")).not.toHaveAttribute("href");
});

test("Markdown strips inline styles, arbitrary classes, IDs, rehype-attr comments, and non-markdown tags", async () => {
  await read(
    [
      '<div id="app-root" class="fixed inset-0 z-50" style="position:fixed;inset:0" data-slot="spoof">Notice</div>',
      "",
      "Annotated<!--rehype:style=color:red&class=fixed&id=injected-->",
      "",
      "<fieldset><legend>Group</legend></fieldset>",
      "",
      '<svg><rect width="10" height="10"></rect></svg>',
      "",
      "<template><p>Hidden</p></template>",
      "",
      '<details open><summary>More</summary><p dir="rtl" lang="ar">Details</p></details>',
    ].join("\n"),
  );
  const notice = await screen.findByText("Notice");
  const markdown = notice.closest('[data-slot="markdown"]')!;
  expect(notice).not.toHaveAttribute("id");
  expect(notice).not.toHaveAttribute("class");
  expect(notice).not.toHaveAttribute("style");
  expect(notice).not.toHaveAttribute("data-slot");

  const annotated = screen.getByText("Annotated");
  expect(annotated).not.toHaveAttribute("style");
  expect(annotated).not.toHaveAttribute("class");
  expect(annotated).not.toHaveAttribute("id");

  expect(markdown.querySelector("fieldset, legend, svg, template")).toBeNull();
  expect(markdown).toHaveTextContent("<fieldset>Group</fieldset>");
  expect(markdown).toHaveTextContent("<svg>");
  expect(markdown).toHaveTextContent("<template>");

  const detailsText = screen.getByText("Details");
  expect(detailsText).toHaveAttribute("dir", "rtl");
  expect(detailsText).toHaveAttribute("lang", "ar");
  expect(detailsText.closest("details")).toHaveAttribute("open");
});

test("markdown-content-002 a completed checklist keeps its formatting and comparison table", async () => {
  await read(
    "**Urgent** *review* ~~obsolete~~\n\n- [x] Signed\n\n| Team | Reviewer |\n|---|---|\n| Finance | Mila |",
  );
  await screen.findByText("Mila", { selector: "td" });
  for (const [selector, word] of [
    ["strong", "Urgent"],
    ["em", "review"],
    ["del", "obsolete"],
  ]) {
    expect(screen.getByText(word, { selector })).toBeVisible();
  }
  const grid = screen.getByRole("table");
  expect(
    Array.from(grid.querySelectorAll("th")).map((cell) => {
      return cell.textContent;
    }),
  ).toStrictEqual(["Team", "Reviewer"]);
  expect(
    Array.from(grid.querySelectorAll("td")).map((cell) => {
      return cell.textContent;
    }),
  ).toStrictEqual(["Finance", "Mila"]);
  expect(screen.getByRole("checkbox")).toBeChecked();
});
test("markdown-content-003 three contact formats preserve their mail recipients", async () => {
  const links = [
    ["ops@example.org", "mailto:ops@example.org"],
    ["Editor", "mailto:ed@example.org"],
    ["Review group", "mailto:ann@example.org,lee@example.org?subject=Draft"],
  ];
  await read(
    "Contact ops@example.org, [Editor](mailto:ed@example.org), or [Review group](mailto:ann@example.org,lee@example.org?subject=Draft).",
  );
  for (const [name, href] of links) {
    const link = await findAction("link", name);
    expect(link).toHaveAttribute("href", href);
    expect(link).toHaveAttribute("target", "_blank");
    expect(link.getAttribute("rel")?.split(" ")).toStrictEqual(
      expect.arrayContaining(["noopener", "noreferrer"]),
    );
  }
});
test("a reply cannot opt a link into launching a Mac app", async () => {
  await read(
    'Contact <a data-mac-app-link="" href="mailto:ops@example.org">Support</a>.',
  );
  const link = await findAction("link", "Support");
  expect(link).toHaveAttribute("href", "mailto:ops@example.org");
  expect(link).not.toHaveAttribute("data-mac-app-link");
});
test("markdown-content-004 a six-digit color retains the written value next to its swatch", async () => {
  await read("Apply #12ABef to the shipping label.");
  await screen.findByText(/shipping label/);
  const marker = document.querySelector(
    '[data-markdown-color-preview="#12ABef" i]',
  );
  expect(marker).toBeVisible();
  expect(screen.getByText(/shipping label/)).toHaveTextContent("#12ABef");
});
test("markdown-content-006 the image loads alongside separate media links", async () => {
  const poster = "https://cdn.example.org/assets/poster.png",
    clip = "https://cdn.example.org/assets/clip.mp4";
  await read(
    [
      `[Poster file](${poster})`,
      `![Spring poster](${poster})`,
      `[Watch clip](${clip})`,
    ].join("\n\n"),
  );
  const img = await screen.findByRole("img", { name: "Spring poster" });
  fireEvent.load(img);
  expect(img).toBeVisible();
  expect(img).toHaveAttribute("src", poster);
  expect(getAction("link", "Watch clip")).toHaveAttribute("href", clip);
  expect(getAction("link", "Poster file")).toHaveAttribute("href", poster);
});

test("Long bare URLs show a short label and retain their destination", async () => {
  const short = "https://example.com/".padEnd(80, "a");
  const long = short + "?callback=" + "b".repeat(200);
  const name = "Read the full document";
  await read([short, long, `[${name}](${long})`].join("\n\n"));

  const clipped = await findAction("link", long.slice(0, 77) + "...");
  expect(clipped).toHaveAttribute("href", long);
  expect(getAction("link", short)).toHaveAttribute("href", short);
  expect(getAction("link", name)).toHaveAttribute("href", long);
});

test("a Markdown patch shows each file and copies the original diff", async () => {
  const clipboard = context.mocks.browser.clipboardWriteText();
  const patch = [
    "diff --git a/a.ts b/a.ts",
    "--- a/a.ts",
    "+++ b/a.ts",
    "@@ -1 +1 @@",
    "-const x = 1;",
    "+const x = 2;",
    "diff --git a/b.ts b/b.ts",
    "--- a/b.ts",
    "+++ b/b.ts",
    "@@ -1 +1 @@",
    "-old",
    "+new",
  ].join("\n");
  await read(
    ["~~~diff", patch, "~~~", "", "~~~diff", "-before", "+after", "~~~"].join(
      "\n",
    ),
  );
  await waitFor(() => {
    const files = document.querySelectorAll("diffs-container");
    expect(files).toHaveLength(2);
    expect(files[0].shadowRoot?.querySelector("pre")).toHaveTextContent(
      "const x = 2;",
    );
    expect(files[1].shadowRoot?.querySelector("pre")).toHaveTextContent("new");
  });
  expect(
    document.querySelector("[data-patch-preview] > pre"),
  ).not.toBeInTheDocument();
  expect(screen.getByRole("code")).toHaveTextContent("-before +after");
  const buttons = screen.getAllByLabelText("Copy to clipboard");
  click(buttons[0]);
  await waitFor(() => {
    expect(clipboard.writes).toStrictEqual([patch + "\n"]);
  });
});

test("an incomplete patch keeps its original text available", async () => {
  const patch =
    "--- a/notes.txt\n+++ b/notes.txt\n@@ -1,8 +1,8 @@\n-before\n+after";
  await read(["~~~diff", patch, "~~~"].join("\n"));
  const source = await screen.findByRole("code");
  expect(source).toHaveTextContent("@@ -1,8 +1,8 @@");
  expect(source).toHaveTextContent("-before +after");
  expect(source).toBeVisible();
});

test("markdown-interactions-001 copying the second snippet writes its exact text to the clipboard", async () => {
  const sample = 'const second = "beta";';
  const clipboard = context.mocks.browser.clipboardWriteText();
  const path = completedMarkdownReply(
    context,
    [
      "~~~typescript",
      'const first = "alpha";',
      "~~~",
      "",
      "~~~typescript",
      sample,
      "~~~",
    ].join("\n"),
  );
  await setupPage({ context, path });
  const buttons = await screen.findAllByLabelText("Copy to clipboard");
  expect(buttons).toHaveLength(2);
  click(buttons[1]);
  await waitFor(() => {
    return expect(clipboard.writes).toStrictEqual([sample + "\n"]);
  });
});
test("markdown-interactions-003 run completion preserves one copy of each rich message element", async () => {
  const chat = createMarkdownChatFixture(context),
    runId = crypto.randomUUID();
  const text = [
    "# Ledger digest",
    "",
    "**Signed** and *reviewed*",
    "",
    "~~~typescript",
    "const total = 2;",
    "~~~",
    "",
    "| A | B |",
    "|---|---|",
    "| 1 | 2 |",
    "",
    "> Quoted sum",
    "",
    "- open item",
    "",
    String.raw`\(x+2\) [Record][ref] <trial>literal</trial>`,
    "",
    "![Stable image](https://cdn.example.org/stable.png)",
    "",
    "[ref]: https://example.org/record",
  ].join("\n");
  const rows = [
    chat.inputPrompt("Audit the digest", { seqId: 1, runId }),
    chat.outputMessage(text, { seqId: 2, runId }),
  ];
  chat.install({
    rows: () => {
      return rows;
    },
  });
  await setupPage({ context, path: chat.path });
  await screen.findByRole("heading", { name: "Ledger digest" });
  const checkDigest = () => {
    const reply = screen
      .getByRole("heading", { name: "Ledger digest" })
      .closest('[data-role="assistant"]');
    if (!reply) {
      throw new Error("Missing digest response");
    }
    for (const selector of [
      "h1",
      "strong",
      "em",
      "pre code",
      "table",
      "blockquote",
      "ul",
      'img[alt="Stable image"]',
    ]) {
      expect(reply.querySelectorAll(selector)).toHaveLength(1);
    }
    expect(reply.querySelector("annotation")?.textContent).toBe("x+2");
    expect(
      reply.querySelector('a[href="https://example.org/record"]'),
    ).toHaveTextContent("Record");
    expect(reply).toHaveTextContent("<trial>literal</trial>");
  };
  await screen.findByText("x+2", { selector: "annotation" });
  checkDigest();
  await expect(screen.findByLabelText("Stop")).resolves.toBeVisible();
  rows.push(chat.runCompleted({ seqId: 3, runId }));
  context.mocks.ably.trigger(chat.realtimeTopic);
  await waitFor(() => {
    return expect(screen.queryByLabelText("Stop")).toBeNull();
  });
  checkDigest();
});

test("clicking a Markdown table does not focus its scroll viewport", async () => {
  await read(
    "| Option | Experience | Limit |\n|---|---|---|\n| A | Drill down in the popover | Needs folder listing |",
  );
  const cell = await screen.findByText("Drill down in the popover", {
    selector: "td",
  });
  const viewport = cell.closest<HTMLElement>(
    '[data-slot="scroll-area-viewport"]',
  );
  expect(viewport).not.toHaveAttribute("tabindex");

  const user = userEvent.setup({ delay: null });
  await user.click(cell);
  expect(viewport).not.toHaveFocus();
});

test("bare URLs stop before adjacent CJK punctuation, backticks, unmatched brackets, and glued prose", async () => {
  const prUrl = "https://github.com/okou-ai/okou/pull/56082";
  const wikiUrl = "https://en.wikipedia.org/wiki/Foo_(bar)";
  const ipv6Url = "https://[2001:db8::1]:8080/report.md?filter=items[0]";
  const braceUrl = "https://example.com/?a={b}";
  const zhWikiUrl = "https://zh.wikipedia.org/wiki/中文";
  const zhCategoryUrl = "https://zh.wikipedia.org/wiki/Category:中文";
  const zhMiddleDotUrl = "https://zh.wikipedia.org/wiki/列奥纳多·达·芬奇";
  const zhMixedUrl = "https://example.com/中文2024年报告";
  const zhQueryUrl = "https://example.com/?q=中文";
  const ftpUrl = "ftp://files.example.com/report.txt";

  await read(
    [
      `- **PR**：${prUrl}（\`MERGED\`，合并时间 \`2026-12-13T14:37:27Z\`，合并者 \`seven332\`）`,
      "",
      `[see https://example.com/one] and {https://example.com/two} and (${wikiUrl})`,
      "",
      `${ipv6Url}（说明） and ${braceUrl}（参数）`,
      "",
      `${zhWikiUrl}（百科）、${zhCategoryUrl}（分类）、${zhMiddleDotUrl}（画家）、${zhMixedUrl}（报告）、${zhQueryUrl}（查询）`,
      "",
      `${prUrl}已合并 and https://example.com/path的说明 and https://example.com.说明 and https://example.com/dash——说明`,
      "",
      "www.example.com（官网） and www.foo_bar.com and ops@example.org（联系） and www.support@example.org（客服） and www.sub.support@example.org（分组）",
      "",
      `https://example.com/a\`code\`b and "https://example.com/quoted" and 'https://example.com/single'`,
      "",
      `${ftpUrl}（下载）`,
    ].join("\n"),
  );

  const prLinks = queryAllByRoleFast("link").filter((link) => {
    return link.getAttribute("href") === prUrl;
  });
  expect(prLinks).toHaveLength(2);
  const prItem = prLinks[0]?.closest("li");
  expect(prItem).toBeInTheDocument();
  expect(prItem?.textContent).toBe(
    `PR：${prUrl}（MERGED，合并时间 2026-12-13T14:37:27Z，合并者 seven332）`,
  );
  const prCodes = Array.from(prItem?.querySelectorAll("code") ?? []).map(
    (code) => {
      return code.textContent;
    },
  );
  expect(prCodes).toStrictEqual(["MERGED", "2026-12-13T14:37:27Z", "seven332"]);

  for (const [label, href] of [
    ["https://example.com/one", "https://example.com/one"],
    ["https://example.com/two", "https://example.com/two"],
    [wikiUrl, wikiUrl],
    [ipv6Url, "https://[2001:db8::1]:8080/report.md?filter=items%5B0%5D"],
    [braceUrl, "https://example.com/?a=%7Bb%7D"],
    [zhWikiUrl, "https://zh.wikipedia.org/wiki/%E4%B8%AD%E6%96%87"],
    [
      zhCategoryUrl,
      "https://zh.wikipedia.org/wiki/Category:%E4%B8%AD%E6%96%87",
    ],
    [
      zhMiddleDotUrl,
      "https://zh.wikipedia.org/wiki/%E5%88%97%E5%A5%A5%E7%BA%B3%E5%A4%9A%C2%B7%E8%BE%BE%C2%B7%E8%8A%AC%E5%A5%87",
    ],
    [
      zhMixedUrl,
      "https://example.com/%E4%B8%AD%E6%96%872024%E5%B9%B4%E6%8A%A5%E5%91%8A",
    ],
    [zhQueryUrl, "https://example.com/?q=%E4%B8%AD%E6%96%87"],
    ["https://example.com/path", "https://example.com/path"],
    ["https://example.com", "https://example.com"],
    ["https://example.com/dash", "https://example.com/dash"],
    ["www.example.com", "http://www.example.com"],
    ["ops@example.org", "mailto:ops@example.org"],
    ["www.support@example.org", "mailto:www.support@example.org"],
    ["www.sub.support@example.org", "mailto:www.sub.support@example.org"],
    ["https://example.com/a", "https://example.com/a"],
    ["https://example.com/quoted", "https://example.com/quoted"],
    ["https://example.com/single", "https://example.com/single"],
    [ftpUrl, ftpUrl],
  ]) {
    const link = await findAction("link", label);
    expect(link).toHaveAttribute("href", href);
  }

  expect(
    queryAllByRoleFast("link").some((link) => {
      return link.textContent?.includes("www.foo_bar.com") === true;
    }),
  ).toBeFalsy();
  expect(screen.getByText("code", { selector: "code" })).toBeInTheDocument();
  expect(
    screen.getByText(/已合并 and .*的说明 and .*\.说明 and .*——说明/),
  ).toBeInTheDocument();
});

test("bare URLs preserve emphasis, strikethrough, and leading boundary rules alongside CJK prose", async () => {
  await read(
    [
      "**https://example.com/bold**（见下）",
      "",
      "前**https://example.com/slash/**后",
      "",
      "前**（https://example.com/parens）**后",
      "",
      "前**见 https://example.com/a*b（详情）**后",
      "",
      "https://example.com/tail**粗体**",
      "",
      "前~~https://example.com/del~~（旧）",
      "",
      "请看https://example.com/cjk-lead（详情） ❤️https://example.com/heart 1\uFE0F\u20E3https://example.com/keycap",
      "",
      "prefixhttps://example.com/embedded foowww.example.com 123https://example.com/num e\u0301https://example.com/mark url=https://example.com/eq foo_https://example.com/under foo/https://example.com/path [www.example.com][ref] [https://example.com/bracketed][ref] https:// https://.",
    ].join("\n"),
  );

  for (const [href, selector] of [
    ["https://example.com/bold", "strong"],
    ["https://example.com/slash/", "strong"],
    ["https://example.com/parens", "strong"],
    ["https://example.com/a*b", "strong"],
    ["https://example.com/del", "del"],
  ]) {
    const link = await findAction("link", href);
    expect(link).toHaveAttribute("href", href);
    expect(link.closest(selector)).toBeInTheDocument();
  }

  const tailLink = await findAction("link", "https://example.com/tail");
  expect(tailLink).toHaveAttribute("href", "https://example.com/tail");
  expect(screen.getByText("粗体", { selector: "strong" })).toBeInTheDocument();

  for (const href of [
    "https://example.com/cjk-lead",
    "https://example.com/heart",
    "https://example.com/keycap",
  ]) {
    const link = await findAction("link", href);
    expect(link).toHaveAttribute("href", href);
  }

  const allHrefs = queryAllByRoleFast("link").map((link) => {
    return link.getAttribute("href");
  });
  for (const rejected of [
    "https://example.com/embedded",
    "http://www.example.com",
    "https://example.com/num",
    "https://example.com/mark",
    "https://example.com/eq",
    "https://example.com/under",
    "https://example.com/path",
    "https://example.com/bracketed",
  ]) {
    expect(allHrefs).not.toContain(rejected);
  }
  expect(
    screen.getByText(/prefixhttps:\/\/example\.com\/embedded/),
  ).toBeInTheDocument();
});

test("a standalone bare ftp URL still links without syntax-rich markers", async () => {
  const ftpUrl = "ftp://files.example.com/archive.tar.gz";
  await read(ftpUrl);
  const link = await findAction("link", ftpUrl);
  expect(link).toHaveAttribute("href", ftpUrl);
});

test("bare URLs roll back unclosed brackets and stop before backslashes, emojis, symbols, and entities", async () => {
  const prUrl = "https://github.com/okou-ai/okou/pull/56082";
  const zhParenWikiUrl = "https://zh.wikipedia.org/wiki/Python_(编程语言)";
  const enDashWikiUrl = "https://en.wikipedia.org/wiki/2025–26_NBA_season";
  const jaMiddleDotWikiUrl =
    "https://ja.wikipedia.org/wiki/レオナルド・ダ・ヴィンチ";

  await read(
    [
      `${prUrl}(\`MERGED\`) and ${prUrl}(已合并，详情) and ${prUrl}[已合并，详情]`,
      "",
      `https://example.com(详情) and https://example.com[1] and www.example.com(官网)`,
      "",
      `${zhParenWikiUrl}（词条）、${enDashWikiUrl}（赛季）、${jaMiddleDotWikiUrl}（人物）`,
      "",
      "https://example.com/break\\\n第二行",
      "",
      String.raw`https://example.com/formula\(x+1\) and https://example.com/escaped\*literal\*`,
      "",
      "https://example.com/pr/1🎉已合并 and https://example.com/pr/2→查看 and https://example.com/page～欢迎 and https://example.com/entity&#39;说明 and «https://example.com/guillemet» and ‹https://example.com/single-guillemet› and https://example.com/bullet•说明",
      "",
      "https://example.com:说明 and https://example.com:8080:说明 and https://example.com--说明 and https://example.com_说明 and www.example.com:官网 and https://[2001:db8::1]:说明 and https://中文-测试.example.com/路径（IDN） and https://中文.example.com:说明 and https://中文.example.com-说明 and https://www.中文.com/path and https://münchen.de/path and www.sub.münchen.de/path and https://example.com.说明 and 前**https://例子.测试**后 and https://example.com/c++",
    ].join("\n"),
  );

  const prLinks = queryAllByRoleFast("link").filter((link) => {
    return link.getAttribute("href") === prUrl;
  });
  expect(prLinks).toHaveLength(3);
  const prParagraph = prLinks[0]?.closest("p");
  expect(prParagraph).toBeInTheDocument();
  expect(prParagraph?.textContent).toBe(
    `${prUrl}(MERGED) and ${prUrl}(已合并，详情) and ${prUrl}[已合并，详情]`,
  );
  expect(prParagraph?.querySelector("code")?.textContent).toBe("MERGED");

  for (const [label, href] of [
    ["https://example.com", "https://example.com"],
    ["www.example.com", "http://www.example.com"],
    [
      zhParenWikiUrl,
      "https://zh.wikipedia.org/wiki/Python_(%E7%BC%96%E7%A8%8B%E8%AF%AD%E8%A8%80)",
    ],
    [enDashWikiUrl, "https://en.wikipedia.org/wiki/2025%E2%80%9326_NBA_season"],
    [
      jaMiddleDotWikiUrl,
      "https://ja.wikipedia.org/wiki/%E3%83%AC%E3%82%AA%E3%83%8A%E3%83%AB%E3%83%89%E3%83%BB%E3%83%80%E3%83%BB%E3%83%B4%E3%82%A3%E3%83%B3%E3%83%81",
    ],
    ["https://example.com/break", "https://example.com/break"],
    ["https://example.com/formula", "https://example.com/formula"],
    ["https://example.com/escaped", "https://example.com/escaped"],
    ["https://example.com/pr/1", "https://example.com/pr/1"],
    ["https://example.com/pr/2", "https://example.com/pr/2"],
    ["https://example.com/page", "https://example.com/page"],
    ["https://example.com/entity", "https://example.com/entity"],
    ["https://example.com/guillemet", "https://example.com/guillemet"],
    [
      "https://example.com/single-guillemet",
      "https://example.com/single-guillemet",
    ],
    ["https://example.com/bullet", "https://example.com/bullet"],
    ["https://example.com:8080", "https://example.com:8080"],
    ["https://[2001:db8::1]", "https://[2001:db8::1]"],
    [
      "https://中文-测试.example.com/路径",
      "https://%E4%B8%AD%E6%96%87-%E6%B5%8B%E8%AF%95.example.com/%E8%B7%AF%E5%BE%84",
    ],
    ["https://www.中文.com/path", "https://www.%E4%B8%AD%E6%96%87.com/path"],
    ["https://münchen.de/path", "https://m%C3%BCnchen.de/path"],
    ["www.sub.münchen.de/path", "http://www.sub.m%C3%BCnchen.de/path"],
    ["https://例子.测试", "https://%E4%BE%8B%E5%AD%90.%E6%B5%8B%E8%AF%95"],
    ["https://example.com/c++", "https://example.com/c++"],
  ]) {
    const link = queryAllByRoleFast("link").find((candidate) => {
      return (
        candidate.textContent?.trim() === label &&
        candidate.getAttribute("href") === href
      );
    });
    expect(link).toBeInTheDocument();
  }

  expect(
    queryAllByRoleFast("link").filter((link) => {
      return link.getAttribute("href") === "https://example.com";
    }),
  ).toHaveLength(6);
  expect(
    queryAllByRoleFast("link").filter((link) => {
      return (
        link.getAttribute("href") === "https://%E4%B8%AD%E6%96%87.example.com"
      );
    }),
  ).toHaveLength(2);
  expect(
    queryAllByRoleFast("link").filter((link) => {
      return link.getAttribute("href") === "http://www.example.com";
    }),
  ).toHaveLength(2);

  const breakLink = await findAction("link", "https://example.com/break");
  const breakParagraph = breakLink.closest("p");
  expect(breakParagraph?.querySelector("br")).toBeInTheDocument();
  expect(breakParagraph?.textContent).toBe("https://example.com/break第二行");

  const formulaLink = await findAction("link", "https://example.com/formula");
  const formulaParagraph = formulaLink.closest("p");
  expect(formulaParagraph?.querySelector("annotation")?.textContent).toBe(
    "x+1",
  );
  expect(formulaParagraph?.querySelector("em")).toBeNull();
  expect(formulaParagraph?.textContent).toContain("*literal*");

  const symbolLink = await findAction("link", "https://example.com/pr/1");
  expect(symbolLink.closest("p")?.textContent).toBe(
    "https://example.com/pr/1🎉已合并 and https://example.com/pr/2→查看 and https://example.com/page～欢迎 and https://example.com/entity'说明 and «https://example.com/guillemet» and ‹https://example.com/single-guillemet› and https://example.com/bullet•说明",
  );

  const portLink = await findAction("link", "https://example.com:8080");
  expect(portLink.closest("p")?.textContent).toBe(
    "https://example.com:说明 and https://example.com:8080:说明 and https://example.com--说明 and https://example.com_说明 and www.example.com:官网 and https://[2001:db8::1]:说明 and https://中文-测试.example.com/路径（IDN） and https://中文.example.com:说明 and https://中文.example.com-说明 and https://www.中文.com/path and https://münchen.de/path and www.sub.münchen.de/path and https://example.com.说明 and 前https://例子.测试后 and https://example.com/c++",
  );
  expect(
    (await findAction("link", "https://例子.测试")).closest("strong")
      ?.textContent,
  ).toBe("https://例子.测试");
});
