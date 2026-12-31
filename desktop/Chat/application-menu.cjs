"use strict";
const {
  app,
  BrowserWindow,
  clipboard,
  dialog,
  Menu,
  MenuItem,
} = require("electron");
const {
  chatCloseAction,
  commandWAction,
  internal,
  trustedFrame,
} = require("./policy.cjs");

// The verified page owns navigation and layout. Only the main process owns
// native actions and shortcuts.
function installApplicationMenu(
  win,
  origin,
  { ready, settings, canRetry, retry, updates, quit, onZoom },
) {
  const contents = win.webContents;
  let subscribed = false;
  let canCreateProject = false;
  let canCloseTab = false;
  let list = null;
  let canUpdate = false;
  const active = () =>
    !win.isDestroyed() &&
    ready() &&
    win.isFocused() &&
    internal(contents.getURL(), origin);
  const recovery = () => !win.isDestroyed() && win.isFocused() && canRetry();
  const canRefresh = () =>
    (active() || recovery()) && BrowserWindow.getAllWindows().length === 1;
  const chatItem = (id, action) => ({
    ...action,
    id,
    click() {
      if (active() && item(id).enabled) return action.click();
    },
  });
  // The renderer resolves user bindings at keydown, including while recording.
  const pageItem = (id, label) => ({
    id,
    label,
    click() {
      if (active() && subscribed && item(id).enabled) {
        contents.send("chat:command", id);
      }
    },
  });
  // Electron's zoom-changed event covers the mouse wheel only. Keep the
  // built-in menu actions and follow the zoom of the chat window alone.
  function zoomItem(role) {
    const item = new MenuItem({ id: role, role });
    const zoom = item.click;
    item.click = (event, focused, target) => {
      zoom(event, focused, target);
      if (target === contents && internal(contents.getURL(), origin)) onZoom();
    };
    return item;
  }
  function performClose(action) {
    if (action === "closeTab") contents.send("chat:command", action);
    if (action === "home") contents.send("chat:home");
    if (action === "close") win.close();
  }
  const separator = { type: "separator" };
  const menu = Menu.buildFromTemplate([
    {
      label: app.name,
      submenu: [
        { role: "about" },
        {
          id: "updates",
          label: "Check for Updates…",
          click: () => {
            if (active() && canUpdate) updates();
          },
        },
        separator,
        chatItem("settings", settings),
        separator,
        { role: "hide" },
        { role: "hideOthers" },
        { role: "unhide" },
        separator,
        { label: "Quit Okou", accelerator: "Command+Q", click: quit },
      ],
    },
    {
      label: "File",
      submenu: [
        pageItem("newChat", "New Chat"),
        pageItem("newProject", "Create Project…"),
        // Keep Command-L in the page so a focused terminal or remote
        // desktop can receive it. An explicit menu click copies this URL.
        chatItem("copyLink", {
          label: "Copy Current Link",
          click: () =>
            clipboard.writeText(contents.getURL()).catch(() => {
              if (!win.isDestroyed())
                void dialog.showMessageBox(win, {
                  message: "Could not copy the link.",
                });
            }),
        }),
        separator,
        {
          id: "close",
          label: "Close Window",
          accelerator: "Command+W",
          click() {
            const focused = BrowserWindow.getFocusedWindow();
            if (focused !== win) focused?.close();
            else if (recovery()) win.close();
            else if (active())
              performClose(chatCloseAction(contents, origin, canCloseTab));
          },
        },
      ],
    },
    {
      label: "Edit",
      submenu: [
        { role: "undo" },
        { role: "redo" },
        separator,
        { role: "cut" },
        { role: "copy" },
        { role: "paste" },
        { role: "pasteAndMatchStyle" },
        { role: "selectAll" },
        separator,
        // The page chooses the search shortcut for the current sidebar.
        pageItem("searchWorkspace", "Search Workspace…"),
      ],
    },
    {
      label: "View",
      submenu: [
        pageItem("toggleChatList", "Show Chat List"),
        {
          id: "refresh",
          label: "Refresh Okou",
          accelerator: "Command+R",
          click() {
            if (!canRefresh()) return;
            if (recovery()) retry();
            else contents.reload();
          },
        },
        separator,
        zoomItem("resetZoom"),
        zoomItem("zoomIn"),
        zoomItem("zoomOut"),
        separator,
        { role: "togglefullscreen", id: "fullscreen" },
      ],
    },
    {
      role: "windowMenu",
      submenu: [
        { role: "minimize", id: "minimize" },
        { role: "zoom", id: "zoom" },
        separator,
        { role: "front" },
      ],
    },
    {
      role: "help",
      submenu: [pageItem("showShortcuts", "Keyboard Shortcuts")],
    },
  ]);
  const item = (id) => menu.getMenuItemById(id);
  function update() {
    const focused = BrowserWindow.getFocusedWindow();
    const chat = active();
    const page = chat && subscribed;
    const full = focused?.isFullScreen();
    item("settings").enabled = chat;
    item("updates").enabled = chat && canUpdate;
    item("refresh").enabled = canRefresh();
    item("close").enabled = focused === win ? chat || recovery() : !!focused;
    const action = chat && chatCloseAction(contents, origin, canCloseTab);
    item("close").label =
      action === "closeTab"
        ? "Close Tab"
        : action === "home"
          ? "Return Home"
          : "Close Window";
    for (const id of [
      "newChat",
      "copyLink",
      "searchWorkspace",
      "showShortcuts",
    ])
      item(id).enabled = page;
    item("newProject").enabled = page && canCreateProject;
    item("toggleChatList").enabled = page && list !== null;
    item("toggleChatList").label =
      list === "shown" ? "Hide Chat List" : "Show Chat List";
    item("fullscreen").label = full ? "Exit Full Screen" : "Enter Full Screen";
    item("fullscreen").enabled = !!focused;
    item("minimize").enabled = item("zoom").enabled = !!focused && !full;
  }
  function focused() {
    // A SwiftUI viewer may have installed its own AppKit menu on focus.
    if (!win.isDestroyed()) Menu.setApplicationMenu(menu);
    update();
  }
  if (win.isFocused()) focused();
  else update();
  app.on("browser-window-focus", focused);
  app.on("browser-window-blur", update);
  win.once("closed", () => {
    app.off("browser-window-focus", focused);
    app.off("browser-window-blur", update);
  });
  function observeWindow(window) {
    for (const event of ["enter-full-screen", "leave-full-screen", "closed"])
      window.on(event, update);
  }
  observeWindow(win);
  contents.on("did-create-window", (popup) => {
    observeWindow(popup);
    update();
  });
  contents.on("did-navigate", update);
  contents.on("did-navigate-in-page", update);
  contents.on("did-start-navigation", (event) => {
    if (event.isMainFrame && !event.isSameDocument) {
      subscribed = false;
      canCloseTab = false;
      list = null;
      update();
    }
  });
  contents.ipc.on(
    "chat:menu-state",
    (event, listening, state, newProject, closeTab) => {
      if (!trustedFrame(event, contents, origin) || !ready()) return;
      subscribed = listening === true;
      canCreateProject = newProject === true;
      canCloseTab = subscribed && closeTab === true;
      list = state === "shown" || state === "hidden" ? state : null;
      update();
    },
  );
  contents.on("before-input-event", (event, input) => {
    if (!active()) return;
    const action = commandWAction(input, contents, origin, canCloseTab);
    if (!action) return;
    event.preventDefault();
    performClose(action);
  });
  return (computer) => {
    canUpdate = computer?.canCheckForUpdates === true;
    update();
  };
}

module.exports = { installApplicationMenu };
