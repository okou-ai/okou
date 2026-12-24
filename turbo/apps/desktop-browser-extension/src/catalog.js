import { check, integer, list, safeName, text, webOrigin } from "./common.js";

function resource(ctx, item) {
  const origin = webOrigin(item.url);
  if (!origin) return [];
  return [
    {
      ref: ctx.scope.save("url", item.url),
      origin,
      title: safeName(item.title),
    },
  ];
}
function page(args, items) {
  const start = integer(args.offset ?? 0, 10000);
  const limit = integer(args.limit ?? 25, 100, 1);
  const end = start + limit;
  return {
    items: items.slice(start, end),
    nextOffset: end < items.length ? end : null,
  };
}
async function history(ctx, args) {
  const endTime =
    args.until === undefined ? Date.now() : Date.parse(text(args.until));
  const startTime =
    args.from === undefined ? endTime - 86400000 : Date.parse(text(args.from));
  check(
    startTime >= 0 &&
      startTime < endTime &&
      endTime - startTime <= 31 * 86400000,
    "Choose a valid history interval of at most 31 days.",
  );
  const items = await chrome.history.search({
    text: text(args.query),
    startTime,
    endTime,
    maxResults: integer(args.limit ?? 10, 100, 1),
  });
  return {
    items: items.flatMap((item) =>
      resource(ctx, item).map((r) => ({
        ...r,
        lastVisitedAt: item.lastVisitTime,
      })),
    ),
  };
}
function bookmark(ctx, item) {
  if (item.url && !webOrigin(item.url)) return [];
  return [
    {
      id: ctx.scope.save("bookmark", {
        id: item.id,
        title: item.title,
        url: item.url,
        parent: item.parentId,
      }),
      title: safeName(item.title),
      folder: !item.url,
      ...(item.url ? resource(ctx, item)[0] : {}),
    },
  ];
}
async function liveBookmark(ctx, id) {
  const saved = ctx.scope.get("bookmark", id);
  const [item] = await chrome.bookmarks.get(saved.id);
  check(
    item &&
      item.title === saved.title &&
      item.url === saved.url &&
      item.parentId === saved.parent,
    "Bookmark changed. Search again.",
  );
  return item;
}
async function readBookmarks(ctx, a, op) {
  if (op === "bookmarks.search") {
    const result = page(a, await chrome.bookmarks.search(text(a.query)));
    return {
      ...result,
      items: result.items.flatMap((item) => bookmark(ctx, item)),
    };
  }
  if (op === "bookmarks.getTree" || op === "bookmarks.getSubTree") {
    const roots =
      op === "bookmarks.getTree"
        ? await chrome.bookmarks.getTree()
        : await chrome.bookmarks.getSubTree((await liveBookmark(ctx, a.id)).id);
    const rows = [];
    const visit = (node, depth) => {
      rows.push({ node, depth });
      for (const child of node.children ?? []) visit(child, depth + 1);
    };
    for (const root of roots) visit(root, 0);
    const result = page(a, rows);
    return {
      ...result,
      items: result.items.flatMap(({ node, depth }) =>
        bookmark(ctx, node).map((x) => ({ ...x, depth })),
      ),
    };
  }
  const item = await liveBookmark(ctx, a.id);
  if (op === "bookmarks.get") return { items: bookmark(ctx, item) };
  const result = page(a, await chrome.bookmarks.getChildren(item.id));
  return {
    ...result,
    items: result.items.flatMap((node) => bookmark(ctx, node)),
  };
}

async function editBookmark(ctx, a, op) {
  const item = op === "bookmarks.create" ? null : await liveBookmark(ctx, a.id);
  const parent = a.parent ? await liveBookmark(ctx, a.parent) : null;
  if (parent) check(!parent.url);
  const url = a.ref ? ctx.scope.get("url", a.ref) : undefined;
  const title = a.title === undefined ? undefined : text(a.title);
  ctx.check();
  let result;
  switch (op) {
    case "bookmarks.create":
      check(title && (url || a.folder === true));
      result = await chrome.bookmarks.create({
        title,
        url,
        parentId: parent?.id,
      });
      break;
    case "bookmarks.move":
      check(parent);
      result = await chrome.bookmarks.move(item.id, { parentId: parent.id });
      break;
    case "bookmarks.update":
      check(title || url);
      result = await chrome.bookmarks.update(item.id, { title, url });
      break;
    case "bookmarks.remove":
      // Never remove a subtree implicitly.
      await chrome.bookmarks.remove(item.id);
      return { removed: true };
  }
  return { items: bookmark(ctx, result) };
}

function toWindow(ctx, win) {
  check(win && !win.incognito && win.type === "normal");
  return {
    id: ctx.scope.save("window", win.id),
    focused: win.focused,
    state: win.state,
  };
}
async function liveWindow(ctx, id) {
  const win = await chrome.windows.get(ctx.scope.get("window", id));
  check(!win.incognito && win.type === "normal");
  return win;
}
function toGroup(ctx, group) {
  return {
    id: ctx.scope.save("group", group.id),
    title: safeName(group.title),
    color: group.color,
    collapsed: group.collapsed,
  };
}
async function groupTabs(ctx, id) {
  const groupId = ctx.scope.get("group", id);
  const tabs = await chrome.tabs.query({ groupId });
  check(tabs.length && tabs.every(ctx.eligible));
  return { groupId, tabs };
}
async function tabInfo(ctx, tab, icons) {
  let icon;
  if (icons) {
    const url = new URL(chrome.runtime.getURL("/_favicon/"));
    url.searchParams.set("pageUrl", tab.url);
    url.searchParams.set("size", "16");
    const res = await fetch(url).catch(() => null);
    if (res?.ok) {
      const bytes = new Uint8Array(await res.arrayBuffer());
      if (bytes.length <= 4096)
        icon = "data:image/png;base64," + btoa(String.fromCharCode(...bytes));
    }
  }
  return {
    ...ctx.describe(tab),
    title: safeName(tab.title),
    ...resource(ctx, tab)[0],
    pinned: tab.pinned,
    window: ctx.scope.save("window", tab.windowId),
    group: tab.groupId >= 0 ? ctx.scope.save("group", tab.groupId) : null,
    icon,
  };
}
async function queryTabs(ctx, a) {
  const options = { windowType: "normal" };
  if (a.window) options.windowId = (await liveWindow(ctx, a.window)).id;
  if (a.group) options.groupId = (await groupTabs(ctx, a.group)).groupId;
  const q = a.query === undefined ? "" : text(a.query).toLowerCase();
  const all = await chrome.tabs.query(options);
  const result = page(
    a,
    all.filter(
      (tab) =>
        ctx.eligible(tab) &&
        [tab.title, webOrigin(tab.url)].some((s) =>
          s?.toLowerCase().includes(q),
        ),
    ),
  );
  return {
    ...result,
    items: await Promise.all(
      result.items.map((tab) => tabInfo(ctx, tab, a.icons === true)),
    ),
  };
}
function checkGrouping(tabs, windowId, group) {
  check(
    tabs.every((tab) => !tab.pinned),
    "Skip pinned tabs. Only unpin them when explicitly requested.",
  );
  check(
    tabs.every((tab) => tab.windowId === windowId) &&
      (!group || group.tabs.every((tab) => tab.windowId === windowId)),
    "Group tabs separately in their original window. Inspect the targets again.",
  );
}
async function editTabs(ctx, a, op, targets) {
  const window = a.window ? await liveWindow(ctx, a.window) : null;
  const group = a.group ? await groupTabs(ctx, a.group) : null;
  const tabs = await Promise.all(
    targets.map((t, i) => ctx.verify(t, a.tabs[i])),
  );
  const ids = tabs.map((t) => t.id);
  ctx.check();
  switch (op) {
    case "tabs.group": {
      const windowId = targets[0].windowId;
      checkGrouping(tabs, windowId, group);
      // Without a destination Chrome moves the tabs into the current window.
      const groupId = await chrome.tabs.group(
        group
          ? { tabIds: ids, groupId: group.groupId }
          : { tabIds: ids, createProperties: { windowId } },
      );
      if (a.title) {
        ctx.check();
        await chrome.tabGroups.update(groupId, { title: text(a.title, 80) });
      }
      const [actual, details] = await Promise.all([
        chrome.tabs.query({ groupId }),
        chrome.tabGroups.get(groupId),
      ]);
      const expected = [
        ...new Set([...ids, ...(group?.tabs.map((t) => t.id) ?? [])]),
      ];
      check(
        details.windowId === windowId &&
          actual.length === expected.length &&
          actual.every(
            (t) =>
              expected.includes(t.id) &&
              ctx.eligible(t) &&
              t.windowId === windowId &&
              !t.pinned,
          ),
        "Group changed. Inspect the group before continuing.",
      );
      return {
        group: toGroup(ctx, details),
        members: actual.map((t) => ctx.describe(t).id),
        count: ids.length,
      };
    }
    case "tabs.move":
      await chrome.tabs.move(ids, {
        index: integer(a.index, 10000, -1),
        windowId: window?.id,
      });
      break;
    case "tabs.ungroup":
      await chrome.tabs.ungroup(ids);
      break;
    case "tabs.update":
      check(ids.length === 1 && typeof a.pinned === "boolean");
      await chrome.tabs.update(ids[0], { pinned: a.pinned });
      break;
    case "tabs.remove":
      await chrome.tabs.remove(ids);
      return { removed: ids.length };
  }
  const actual = await Promise.all(ids.map((id) => chrome.tabs.get(id)));
  check(
    actual.every(
      (t, i) =>
        ctx.eligible(t) &&
        ctx.describe(t).id === a.tabs[i] &&
        (op !== "tabs.ungroup" || t.groupId === -1) &&
        (op !== "tabs.update" || t.pinned === a.pinned) &&
        (!window || t.windowId === window.id),
    ),
    "Tabs changed. Inspect the result before continuing.",
  );
  return {
    items: await Promise.all(actual.map((tab) => tabInfo(ctx, tab, false))),
  };
}

const entries = {
  "history.search": "query from? until? limit?",
  "topSites.list": "",
  "sessions.recent": "limit?",
  "tabs.search": "query? window? group? icons? offset? limit?",
  "tabs.query": "query? window? group? icons? offset? limit?",
  "tabs.get": "tab icons?",
  "tabs.create": "ref",
  "tabs.mark": "tab",
  "bookmarks.get": "id",
  "bookmarks.getChildren": "id offset? limit?",
  "bookmarks.getTree": "offset? limit?",
  "bookmarks.getSubTree": "id offset? limit?",
  "bookmarks.search": "query offset? limit?",
  "tabGroups.query": "window?",
  "tabGroups.get": "id",
  "windows.get": "id",
  "windows.getAll": "",
  "windows.getCurrent": "",
  "windows.getLastFocused": "",
  "changes.list": "",
  "changes.preview": "op args",
  "changes.apply": "preview",
};
export const edits = {
  "bookmarks.create": "title parent? ref? folder?",
  "bookmarks.update": "id title? ref?",
  "bookmarks.remove": "id",
  "bookmarks.move": "id parent",
  "tabs.group": "tabs group? title?",
  "tabs.move": "tabs index window?",
  "tabs.remove": "tabs",
  "tabs.ungroup": "tabs",
  "tabs.update": "tabs pinned",
  "tabGroups.move": "id index",
  "tabGroups.update": "id title? color? collapsed?",
  "windows.create": "",
  "windows.update": "id state",
};
export const catalog = { ...entries, ...edits };

function groupOptions(a) {
  const options = {};
  if (a.title !== undefined) options.title = text(a.title, 80);
  if (a.color !== undefined) {
    check(
      [
        "grey",
        "blue",
        "red",
        "yellow",
        "green",
        "pink",
        "purple",
        "cyan",
        "orange",
      ].includes(a.color),
    );
    options.color = a.color;
  }
  if (a.collapsed !== undefined) {
    check(typeof a.collapsed === "boolean");
    options.collapsed = a.collapsed;
  }
  check(Object.keys(options).length);
  return options;
}
function memberList(ctx, tabs) {
  check(
    tabs.every((tab) => !ctx.busy(tab.id)),
    "Release controlled tabs before reorganizing them.",
  );
  return tabs
    .map(
      (t) =>
        safeName(t.title) +
        " (" +
        webOrigin(t.url) +
        ") · " +
        ctx.describe(t).id.slice(0, 8) +
        " · window " +
        t.windowId +
        " / " +
        t.index +
        " · group " +
        t.groupId +
        (t.pinned ? " · pinned" : " · unpinned"),
    )
    .join("\n");
}
export async function prepareChange(ctx, op, a) {
  check(Object.hasOwn(edits, op));
  // Bind the last verification to the same tabs and window described here.
  const tabs = op.startsWith("tabs.")
    ? await Promise.all(list(a.tabs).map((id) => ctx.tab(id)))
    : null;
  return {
    detail: await describeChange(ctx, op, a, tabs),
    apply: () =>
      tabs ? editTabs(ctx, a, op, tabs) : performCatalog(ctx, op, a),
  };
}
async function describeChange(ctx, op, a, tabs) {
  if (op.startsWith("bookmarks.")) {
    const item =
      op === "bookmarks.create" ? null : await liveBookmark(ctx, a.id);
    const parent = a.parent ? await liveBookmark(ctx, a.parent) : null;
    const url = a.ref ? webOrigin(ctx.scope.get("url", a.ref)) : "";
    if (parent) check(!parent.url);
    if (a.title !== undefined) text(a.title, 180);
    return [
      item?.title,
      webOrigin(item?.url),
      parent?.title,
      a.title,
      url,
      a.folder === true ? "Folder" : "",
    ]
      .filter(Boolean)
      .map(safeName)
      .join(" → ");
  }
  if (tabs) {
    const description = memberList(ctx, tabs);
    switch (op) {
      case "tabs.group": {
        check(!a.group || !a.title, "Rename an existing group separately.");
        const group = a.group ? await groupTabs(ctx, a.group) : null;
        const windowId = tabs[0].windowId;
        checkGrouping(tabs, windowId, group);
        if (group) {
          const details = await chrome.tabGroups.get(group.groupId);
          return (
            description +
            "\nAdd to " +
            safeName(details.title) +
            " (#" +
            group.groupId +
            ") in window " +
            windowId
          );
        }
        return (
          description +
          "\nNew group" +
          (a.title ? " " + safeName(text(a.title, 80)) : "") +
          " in window " +
          windowId
        );
      }
      case "tabs.move": {
        const win = a.window ? await liveWindow(ctx, a.window) : null;
        return (
          description +
          "\nMove to " +
          (win ? "window " + win.id : "current window") +
          " · index " +
          integer(a.index, 10000, -1)
        );
      }
      case "tabs.update":
        check(tabs.length === 1 && typeof a.pinned === "boolean");
        return description + "\n" + (a.pinned ? "Pin" : "Unpin");
      case "tabs.remove":
        return description + "\nClose these tabs? Unsaved changes may be lost.";
      default:
        return description;
    }
  }
  if (op.startsWith("tabGroups.")) {
    const { tabs } = await groupTabs(ctx, a.id);
    const changes =
      op === "tabGroups.move"
        ? "Move to " + integer(a.index, 10000, -1)
        : JSON.stringify(groupOptions(a));
    return memberList(ctx, tabs) + "\n" + changes;
  }
  if (op === "windows.update") {
    const win = await liveWindow(ctx, a.id);
    return "Window " + win.id + " · " + win.state + " → " + text(a.state);
  }
  return "New window";
}
export async function performCatalog(ctx, op, a) {
  if (op.startsWith("bookmarks."))
    return Object.hasOwn(edits, op)
      ? editBookmark(ctx, a, op)
      : readBookmarks(ctx, a, op);
  switch (op) {
    case "history.search":
      return history(ctx, a);
    case "topSites.list":
      return {
        items: (await chrome.topSites.get()).flatMap((site) =>
          resource(ctx, site),
        ),
      };
    case "sessions.recent": {
      const sessions = await chrome.sessions.getRecentlyClosed({
        maxResults: integer(a.limit ?? 10, 25, 1),
      });
      return {
        items: sessions
          .flatMap((s) =>
            (s.tab ? [s.tab] : (s.window?.tabs ?? []))
              .filter((t) => !t.incognito)
              .flatMap((t) => resource(ctx, t)),
          )
          .slice(0, 100),
      };
    }
    case "tabs.search":
    case "tabs.query":
      return queryTabs(ctx, a);
    case "tabs.get":
      return tabInfo(ctx, await ctx.tab(a.tab), a.icons === true);
    case "tabs.create": {
      const url = ctx.scope.get("url", a.ref);
      const win = (
        await chrome.windows.getAll({ windowTypes: ["normal"] })
      ).find((w) => !w.incognito);
      check(win, "No regular Chrome window.");
      return ctx.createTab(win.id, url);
    }
    case "tabs.mark":
      return ctx.mark(await ctx.tab(a.tab));
    case "windows.getAll":
      return {
        items: (await chrome.windows.getAll({ windowTypes: ["normal"] }))
          .filter((w) => !w.incognito)
          .map((w) => toWindow(ctx, w)),
      };
    case "windows.getCurrent":
      return toWindow(ctx, await chrome.windows.getCurrent());
    case "windows.getLastFocused":
      return toWindow(ctx, await chrome.windows.getLastFocused());
    case "windows.get":
      return toWindow(ctx, await liveWindow(ctx, a.id));
    case "windows.create":
      return toWindow(
        ctx,
        await chrome.windows.create({ focused: false, incognito: false }),
      );
    case "windows.update": {
      const win = await liveWindow(ctx, a.id);
      check(["normal", "maximized", "minimized"].includes(a.state));
      ctx.check();
      return toWindow(
        ctx,
        await chrome.windows.update(win.id, { state: a.state }),
      );
    }
    case "tabGroups.query": {
      const windows = a.window
        ? [await liveWindow(ctx, a.window)]
        : await chrome.windows.getAll({ windowTypes: ["normal"] });
      const result = [];
      for (const win of windows.filter((w) => !w.incognito)) {
        for (const g of await chrome.tabGroups.query({ windowId: win.id }))
          result.push(toGroup(ctx, g));
      }
      return page({}, result);
    }
    case "tabGroups.get":
    case "tabGroups.move":
    case "tabGroups.update": {
      const { groupId, tabs } = await groupTabs(ctx, a.id);
      if (op === "tabGroups.get")
        return toGroup(ctx, await chrome.tabGroups.get(groupId));
      check(
        tabs.every((t) => !ctx.busy(t.id)),
        "Group in use.",
      );
      ctx.check();
      if (op === "tabGroups.move")
        return toGroup(
          ctx,
          await chrome.tabGroups.move(groupId, {
            index: integer(a.index, 10000, -1),
          }),
        );
      return toGroup(
        ctx,
        await chrome.tabGroups.update(groupId, groupOptions(a)),
      );
    }
  }
  throw new Error("Unknown operation");
}
