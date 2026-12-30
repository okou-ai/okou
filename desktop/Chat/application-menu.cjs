"use strict";
const {
  app,
  BrowserWindow,
  clipboard,
  dialog,
  ipcMain,
  Menu,
} = require("electron");
const {
  chatCloseAction,
  commandWAction,
  internal,
  trustedFrame,
} = require("./policy.cjs");

// The verified page owns navigation and layout. Only the main process owns
// native actions, shortcuts and the private pipe to the Mac app.
function installApplicationMenu(
  win,
  origin,
  { ready, settings, refresh, updates, quit },
) {
  const contents = win.webContents;
  let subscribed = false;
  let canCreateProject = false;
  let list = null;
  let canUpdate = false;
  const active = () =>
    !win.isDestroyed() &&
    ready() &&
    win.isFocused() &&
    internal(contents.getURL(), origin);
  const chatItem = (id, action) => ({
    ...action,
    id,
    click() {
      if (active() && item(id).enabled) return action.click();
    },
  });
  const pageItem = (id, label, accelerator) => ({
    id,
    label,
    accelerator,
    click() {
      if (active() && subscribed && item(id).enabled) {
        contents.send("chat:command", id);
      }
    },
  });
  function performClose(action) {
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
        pageItem("newChat", "New Chat", "Command+N"),
        pageItem("newProject", "Create Project…", "Shift+Command+N"),
        // Keep Command-L in the page so a focused terminal or remote
        // desktop can receive it. An explicit menu click copies this URL.
        chatItem("copyLink", {
          label: "Copy Current Link",
          toolTip: "⌘L in a chat",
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
            else if (active()) performClose(chatCloseAction(contents, origin));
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
        pageItem("toggleChatList", "Show Chat List", "Command+B"),
        chatItem("refresh", refresh),
        separator,
        { role: "resetZoom" },
        { role: "zoomIn" },
        { role: "zoomOut" },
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
      submenu: [
        // A bare '?' belongs to the editor while typing. The page already
        // handles it when focus is outside a text field.
        {
          ...pageItem("showShortcuts", "Keyboard Shortcuts"),
          toolTip: "Press ? outside a text field",
        },
      ],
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
    item("refresh").enabled =
      chat && BrowserWindow.getAllWindows().length === 1;
    item("close").enabled = focused === win ? chat : !!focused;
    item("close").label =
      chat && chatCloseAction(contents, origin) === "home"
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
  Menu.setApplicationMenu(menu);
  update();
  for (const event of ["browser-window-focus", "browser-window-blur"])
    app.on(event, update);
  function observeWindow(window) {
    for (const event of ["enter-full-screen", "leave-full-screen", "closed"])
      window.on(event, update);
  }
  observeWindow(win);
  contents.on("did-create-window", (popup) => {
    observeWindow(popup);
    update();
  });
  contents.on("did-navigate-in-page", update);
  contents.on("did-start-navigation", (event) => {
    if (event.isMainFrame && !event.isSameDocument) {
      subscribed = false;
      list = null;
      update();
    }
  });
  ipcMain.on("chat:menu-state", (event, listening, state, newProject) => {
    if (!trustedFrame(event, contents, origin) || !ready()) return;
    subscribed = listening === true;
    canCreateProject = newProject === true;
    list = state === "shown" || state === "hidden" ? state : null;
    update();
  });
  contents.on("before-input-event", (event, input) => {
    if (!active()) return;
    const action = commandWAction(input, contents, origin);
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
