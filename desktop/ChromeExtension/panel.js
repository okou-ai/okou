const byId = (id) => document.getElementById(id);
const message = byId("message");
const send = (m) => chrome.runtime.sendMessage(m);
function el(type, content) {
  const node = document.createElement(type);
  if (content) node.textContent = content;
  return node;
}
function button(label, action, style = "") {
  const node = el("button", label);
  node.className = style;
  node.onclick = async () => {
    message.textContent = "";
    try {
      await action();
      await refresh();
    } catch {
      message.textContent =
        "Action unavailable. Check the target in Chrome before continuing.";
    }
  };
  return node;
}
function section(id, title, items, render) {
  const root = byId(id);
  root.replaceChildren();
  if (items.length) root.append(el("h2", title));
  for (const item of items) {
    const card = el("article");
    render(item, card);
    root.append(card);
  }
}
function row(...buttons) {
  const result = el("div");
  result.className = "row";
  result.append(...buttons);
  return result;
}
async function decide(id, approve, data) {
  const result = await send({ kind: "decision", id, approve, data });
  if (result.error) throw new Error();
}
const labels = {
  "context.share": "Share the selected text",
  "history.search": "Search browsing history",
  "sessions.recent": "Read recently closed tabs",
  "topSites.list": "Read frequently visited sites",
  "dialog.respond": "Respond to a page dialog",
  "uploads.attach": "Attach a file to this page",
  "downloads.deliver": "Send a file to your agent",
  "downloads.save": "Save a file on this Mac",
  "assets.bundle": "Send page resources to your agent",
  "media.save": "Save media on this Mac",
  "bookmarks.get": "Read a bookmark",
  "bookmarks.getChildren": "Read a bookmark folder",
  "bookmarks.getTree": "Read the bookmark tree",
  "bookmarks.getSubTree": "Read a bookmark subtree",
  "bookmarks.search": "Search bookmarks",
  "bookmarks.create": "Create a bookmark or folder",
  "bookmarks.move": "Move a bookmark or folder",
  "bookmarks.remove": "Remove a bookmark or empty folder",
  "bookmarks.update": "Edit a bookmark or folder",
  "tabs.group": "Group selected tabs",
  "tabs.move": "Move selected tabs",
  "tabs.remove": "Close selected tabs",
  "tabs.ungroup": "Ungroup selected tabs",
  "tabs.update": "Change a pinned tab",
  "tabGroups.update": "Edit a tab group",
  "tabGroups.move": "Move a tab group",
  "windows.create": "Open a new window",
  "windows.update": "Change a window",
};
function request(item, card) {
  card.append(
    el("h3", labels[item.op] ?? item.op),
    el("small", "Task " + item.run.slice(0, 6) + " · " + item.op),
    el("p", item.detail),
  );
  const deny = button("Decline", () => decide(item.id, false));
  if (item.choose) {
    const file = el("input");
    file.type = "file";
    const { name, size } = item.choose;
    card.append(
      el("p", name + " · " + size + " bytes"),
      file,
      row(
        button(
          "Share file",
          async () => {
            const selected = file.files[0];
            if (!selected || selected.name !== name || selected.size !== size) {
              message.textContent =
                "Select the requested download with the matching name and size.";
              return;
            }
            const data = await new Promise((resolve, reject) => {
              const reader = new FileReader();
              reader.onload = () => resolve(reader.result.split(",")[1]);
              reader.onerror = reject;
              reader.readAsDataURL(selected);
            });
            await decide(item.id, true, data);
          },
          "primary",
        ),
        deny,
      ),
    );
  } else
    card.append(
      row(
        button("Allow once", () => decide(item.id, true), "primary"),
        deny,
      ),
    );
}
function task(item, card) {
  const actions = row();
  if (item.paused)
    actions.append(
      button(
        "Resume",
        () => send({ kind: "resume", run: item.run }),
        "primary",
      ),
    );
  if (item.group)
    actions.append(
      button("Continue chat", () =>
        chrome.tabs.create({ url: "https://app.okou.ai/chats/" + item.group }),
      ),
    );
  actions.append(
    button("Stop", () => send({ kind: "stopTask", run: item.run }), "danger"),
  );
  card.append(
    el("h3", item.name || "Task " + item.run.slice(0, 6)),
    el(
      "p",
      [
        item.paused
          ? "Waiting for you"
          : item.held === 1
            ? "1 controlled tab"
            : item.held + " controlled tabs",
        item.changes
          ? item.changes + (item.changes === 1 ? " change" : " changes")
          : null,
        item.last ? "Last completed · " + item.last : null,
      ]
        .filter(Boolean)
        .join(" · "),
    ),
    actions,
  );
}
function sharing(state, card) {
  const share = state.share;
  const link = new URL("https://app.okou.ai/");
  if (share) {
    link.pathname = "/prompt";
    link.searchParams.set(
      "prompt",
      "In my Mac Chrome profile " +
        state.profileId +
        ", summarize the " +
        (share.selection ? "selection shared using context.share" : "page") +
        " in the tab I marked. Confirm the profile and tab before reading.",
    );
  }
  card.append(
    el("h3", share ? share.origin : "Ask about a page"),
    el(
      "p",
      share
        ? "Start a new chat and ask Okou to summarize this " +
            (share.selection ? "selection." : "page.")
        : "Right-click a page or selected text and choose Ask Okou.",
    ),
    button(
      share ? "Send to new chat" : "Open Okou",
      () => chrome.tabs.create({ url: link.href }),
      "primary",
    ),
  );
}
function download(item, card) {
  card.append(
    el("p", item.name),
    button("Open download", async () => {
      const permission = { permissions: ["downloads.open"] };
      if (!canOpen) {
        canOpen = await chrome.permissions.request(permission);
        if (canOpen)
          message.textContent =
            "Permission granted. Click Open download again.";
        return;
      }
      await chrome.downloads.open(item.id);
    }),
  );
}
let lastState;
let canOpen = false;
async function refresh() {
  const state = await send("status");
  if (state.error) {
    message.textContent = state.error;
    return;
  }
  const json = JSON.stringify(state);
  if (json === lastState) return;
  lastState = json;
  byId("profile").textContent = [
    state.name || "Chrome profile",
    state.code,
  ].join(" · ");
  byId("status").textContent = state.online ? "Connected" : "Offline";
  byId("status").className = state.online ? "online" : "";
  section("requests", "Review in Chrome", state.pending, request);
  section("tasks", "Recent tasks", state.tasks, task);
  section("sharing", "Start a chat", state.online ? [state] : [], sharing);
  if (!state.online)
    byId("sharing").append(
      el("p", "Open Okou Desktop and check Settings → Chrome to reconnect."),
    );
  section("downloads", "Downloads", state.downloads, download);
  byId("stop").hidden = !state.active && !state.tasks.length;
}
byId("stop").onclick = async () => {
  await send("stop");
  await refresh();
};
chrome.permissions
  .contains({ permissions: ["downloads.open"] })
  .then((value) => {
    canOpen = value;
  });
void refresh();
setInterval(refresh, 1200);
