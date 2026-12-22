const pick = document.getElementById("pick");
const stopProfile = document.getElementById("stop");
async function render(action) {
  const state = await chrome.runtime.sendMessage(action);
  document.getElementById("info").textContent = [
    state.name || "Chrome profile",
    state.code,
    state.online ? "Connected" : "Offline",
  ].join(" · ");
  document.getElementById("detail").textContent = !state.online
    ? "Open Chrome settings in Okou Desktop to connect."
    : state.picked
      ? "This tab is marked for your next request in Okou."
      : "Computer Control covers signed-in pages. Requested page content may reach your agent.";
  pick.hidden = !state.online || !state.available || state.picked;
  document.getElementById("panel").textContent = state.pending.length
    ? "Review requests (" + state.pending.length + ")"
    : "Open side panel";
  stopProfile.hidden = !state.active;
}
pick.onclick = () => render("pick");
stopProfile.onclick = () => render("stop");
void render("status");
chrome.windows.getCurrent().then((win) => {
  document.getElementById("panel").onclick = () => {
    void chrome.sidePanel.open({ windowId: win.id });
    window.close();
  };
});
