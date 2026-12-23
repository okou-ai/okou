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
function task(item, card) {
  const actions = row();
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
        item.held === 1 ? "1 tab in use" : item.held + " tabs in use",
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
  byId("reconnect").hidden = state.online;
  section("tasks", "Recent tasks", state.tasks, task);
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
