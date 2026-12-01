// Clicking the toolbar icon opens the app in a tab, or focuses it if it is already open
// (only one copy can be online at a time, because it keeps the same pairing code).
chrome.action.onClicked.addListener(async () => {
  const url = chrome.runtime.getURL("index.html");
  const [ctx] = await chrome.runtime.getContexts({ contextTypes: ["TAB"], documentUrls: [url] });
  if (ctx && ctx.tabId >= 0) {
    const tab = await chrome.tabs.update(ctx.tabId, { active: true });
    chrome.windows.update(tab.windowId, { focused: true });
  } else {
    chrome.tabs.create({ url });
  }
});

chrome.runtime.onInstalled.addListener(d => {
  if (d.reason === "install") chrome.tabs.create({ url: chrome.runtime.getURL("index.html") });
});
