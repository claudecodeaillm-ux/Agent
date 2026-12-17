// 모노드피 리눅스(Electron) 메인 프로세스
// 웹 본체는 워크플로가 src-parts/*.b64를 조립한 www/index.html 을 로드한다.
const { app, BrowserWindow, BrowserView, Menu, Tray, ipcMain, nativeImage, session, shell } = require("electron");
const fs = require("fs");
const path = require("path");
const zlib = require("zlib");

let mainWindow = null;
let tray = null;
let browserView = null; // 에이전트가 조종하는 가상 브라우저

function ensureBrowserView() {
  if (browserView && !browserView.webContents.isDestroyed()) return browserView;
  browserView = new BrowserView({
    webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true },
  });
  const wc = browserView.webContents;
  wc.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//.test(url)) wc.loadURL(url);
    return { action: "deny" };
  });
  const notify = () => {
    if (mainWindow && !mainWindow.isDestroyed()) {
      mainWindow.webContents.send("browser:navigation", {
        url: wc.getURL(),
        title: wc.getTitle(),
        canGoBack: wc.canGoBack(),
        canGoForward: wc.canGoForward(),
        loading: wc.isLoading(),
      });
    }
  };
  wc.on("did-navigate", notify);
  wc.on("did-navigate-in-page", notify);
  wc.on("page-title-updated", notify);
  wc.on("did-start-loading", notify);
  wc.on("did-stop-loading", notify);
  if (mainWindow) mainWindow.setBrowserView(browserView);
  return browserView;
}

function browserState() {
  if (!browserView || browserView.webContents.isDestroyed()) return { open: false };
  const wc = browserView.webContents;
  return {
    open: true,
    url: wc.getURL(),
    title: wc.getTitle(),
    canGoBack: wc.canGoBack(),
    canGoForward: wc.canGoForward(),
    loading: wc.isLoading(),
  };
}

function registerBrowserIpc() {
  ipcMain.handle("browser:open", async (_e, url) => {
    const view = ensureBrowserView();
    if (mainWindow) mainWindow.setBrowserView(view);
    const target = /^https?:\/\//.test(url) ? url : "https://" + url;
    await view.webContents.loadURL(target);
    return browserState();
  });
  ipcMain.handle("browser:setBounds", (_e, bounds) => {
    const view = ensureBrowserView();
    view.setBounds({
      x: Math.round(bounds.x), y: Math.round(bounds.y),
      width: Math.max(0, Math.round(bounds.width)),
      height: Math.max(0, Math.round(bounds.height)),
    });
    return browserState();
  });
  ipcMain.handle("browser:hide", () => {
    if (mainWindow) mainWindow.setBrowserView(null);
    return browserState();
  });
  ipcMain.handle("browser:close", () => {
    if (mainWindow) mainWindow.setBrowserView(null);
    if (browserView) { browserView.webContents.close(); browserView = null; }
    return { open: false };
  });
  ipcMain.handle("browser:back", () => { browserView?.webContents.goBack(); return browserState(); });
  ipcMain.handle("browser:forward", () => { browserView?.webContents.goForward(); return browserState(); });
  ipcMain.handle("browser:reload", () => { browserView?.webContents.reload(); return browserState(); });
  ipcMain.handle("browser:state", () => browserState());

  // 클릭: CSS 셀렉터 또는 보이는 텍스트로 찾기
  ipcMain.handle("browser:click", async (_e, target) => {
    const wc = ensureBrowserView().webContents;
    return wc.executeJavaScript(`(() => {
      const target = ${JSON.stringify(String(target))};
      let el = null;
      try { el = document.querySelector(target); } catch {}
      if (!el) {
        const els = [...document.querySelectorAll('a,button,[role=button],input[type=submit],input[type=button]')];
        el = els.find(e => (e.innerText || e.value || '').trim().includes(target));
      }
      if (!el) return { ok: false, error: '요소를 찾지 못했어요: ' + target };
      el.scrollIntoView({ block: 'center' });
      el.click();
      return { ok: true, text: (el.innerText || el.value || '').trim().slice(0, 100) };
    })()`);
  });

  // 입력: 셀렉터(없으면 포커스된 입력칸)에 텍스트 넣기, submit이면 Enter
  ipcMain.handle("browser:type", async (_e, { selector, text, submit } = {}) => {
    const wc = ensureBrowserView().webContents;
    const result = await wc.executeJavaScript(`(() => {
      const selector = ${JSON.stringify(selector || "")};
      const text = ${JSON.stringify(String(text || ""))};
      let el = selector ? document.querySelector(selector) : document.activeElement;
      if (!el || !('value' in el)) {
        el = document.querySelector('input[type=text],input[type=search],input:not([type]),textarea');
      }
      if (!el) return { ok: false, error: '입력칸을 찾지 못했어요' };
      el.focus();
      const setter = Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el), 'value')?.set;
      if (setter) setter.call(el, text); else el.value = text;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return { ok: true };
    })()`);
    if (result.ok && submit) {
      wc.sendInputEvent({ type: "keyDown", keyCode: "Return" });
      wc.sendInputEvent({ type: "keyUp", keyCode: "Return" });
    }
    return result;
  });

  ipcMain.handle("browser:scroll", async (_e, { x = 0, y = 600 } = {}) => {
    const wc = ensureBrowserView().webContents;
    await wc.executeJavaScript(`window.scrollBy(${Number(x) || 0}, ${Number(y) || 0})`);
    return browserState();
  });

  // 페이지 읽기: 제목, 본문 텍스트(최대 8000자), 링크 목록
  ipcMain.handle("browser:read", async () => {
    const wc = ensureBrowserView().webContents;
    return wc.executeJavaScript(`(() => ({
      url: location.href,
      title: document.title,
      text: (document.body?.innerText || '').slice(0, 8000),
      links: [...document.querySelectorAll('a[href]')]
        .map(a => ({ text: (a.innerText || '').trim().slice(0, 80), href: a.href }))
        .filter(l => l.text && /^https?:/.test(l.href))
        .slice(0, 50),
    }))()`);
  });

  ipcMain.handle("browser:screenshot", async () => {
    const wc = ensureBrowserView().webContents;
    const image = await wc.capturePage();
    return { dataUrl: image.toDataURL() };
  });
}

function findIndexHtml() {
  const candidates = [
    path.join(__dirname, "www", "index.html"), // 패키징된 앱 (electron-builder files 매핑)
    path.join(__dirname, "..", "www", "index.html"), // 저장소 루트에서 실행
    path.join(process.resourcesPath || "", "www", "index.html"),
  ];
  return candidates.find((p) => fs.existsSync(p)) || null;
}

// www/index.html이 없으면 src-parts 조각을 직접 조립한다 (로컬 개발용 폴백)
function assembleFromParts() {
  const partsDir = path.join(__dirname, "..", "src-parts");
  if (!fs.existsSync(partsDir)) return null;
  const parts = fs
    .readdirSync(partsDir)
    .filter((f) => /^part-\d+\.b64$/.test(f))
    .sort();
  if (!parts.length) return null;
  const b64 = parts.map((f) => fs.readFileSync(path.join(partsDir, f), "utf8")).join("");
  const html = zlib.gunzipSync(Buffer.from(b64, "base64"));
  const outDir = path.join(app.getPath("userData"), "www");
  fs.mkdirSync(outDir, { recursive: true });
  const out = path.join(outDir, "index.html");
  fs.writeFileSync(out, html);
  return out;
}

function createWindow() {
  mainWindow = new BrowserWindow({
    width: 1200,
    height: 800,
    minWidth: 420,
    minHeight: 600,
    backgroundColor: "#FFF3EC",
    title: "모노드피",
    autoHideMenuBar: true,
    webPreferences: {
      preload: path.join(__dirname, "preload.js"),
      contextIsolation: true,
      nodeIntegration: false,
      webviewTag: true, // 앱 안 가상 브라우저(<webview>) 활성화
    },
  });

  const indexHtml = findIndexHtml() || assembleFromParts();
  if (indexHtml) {
    mainWindow.loadFile(indexHtml);
  } else {
    mainWindow.loadURL(
      "data:text/html;charset=utf-8," +
        encodeURIComponent("<h1>모노드피</h1><p>www/index.html을 찾을 수 없어요. src-parts 조립이 필요합니다.</p>")
    );
  }

  // 외부 링크는 시스템 브라우저로 연다 (앱 내부 가상 브라우저는 webview가 담당)
  mainWindow.webContents.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//.test(url)) shell.openExternal(url);
    return { action: "deny" };
  });
  mainWindow.webContents.on("will-navigate", (event, url) => {
    if (!url.startsWith("file://")) {
      event.preventDefault();
      if (/^https?:\/\//.test(url)) shell.openExternal(url);
    }
  });

  // webview(가상 브라우저) 안에서 새 창 요청도 시스템 브라우저로
  mainWindow.webContents.on("did-attach-webview", (_event, guestContents) => {
    guestContents.setWindowOpenHandler(({ url }) => {
      if (/^https?:\/\//.test(url)) shell.openExternal(url);
      return { action: "deny" };
    });
  });

  mainWindow.on("closed", () => {
    mainWindow = null;
  });
}

function createTray() {
  const iconPath = [
    path.join(__dirname, "icon.png"),
    path.join(__dirname, "..", "resources", "icon.png"),
  ].find((p) => fs.existsSync(p));
  if (!iconPath) return;
  try {
    tray = new Tray(nativeImage.createFromPath(iconPath).resize({ width: 24, height: 24 }));
    tray.setToolTip("모노드피");
    tray.setContextMenu(
      Menu.buildFromTemplate([
        {
          label: "모노드피 열기",
          click: () => {
            if (mainWindow) {
              mainWindow.show();
              mainWindow.focus();
            } else {
              createWindow();
            }
          },
        },
        { type: "separator" },
        { label: "종료", click: () => app.quit() },
      ])
    );
    tray.on("click", () => {
      if (mainWindow) {
        mainWindow.isVisible() ? mainWindow.hide() : mainWindow.show();
      } else {
        createWindow();
      }
    });
  } catch {
    tray = null; // 트레이 없는 환경에서는 조용히 넘어간다
  }
}

app.whenReady().then(() => {
  // 알림(먼저 말 걸기 등) 권한 허용, 그 외 민감 권한은 기본 거부
  session.defaultSession.setPermissionRequestHandler((_wc, permission, callback) => {
    callback(permission === "notifications" || permission === "media");
  });
  session.defaultSession.setPermissionCheckHandler((_wc, permission) =>
    permission === "notifications" || permission === "media"
  );

  registerBrowserIpc();
  createWindow();
  createTray();

  app.on("activate", () => {
    if (BrowserWindow.getAllWindows().length === 0) createWindow();
  });
});

app.on("window-all-closed", () => {
  if (process.platform !== "darwin") app.quit();
});
