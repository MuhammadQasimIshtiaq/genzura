/* Gupzy Admin for PC. The admin panel is bundled in ./web (it is NOT on the public site).
   How it works: a tiny local server (only inside this app, only on this PC) serves ./web, and Chromium is told that
   "gupzy.com" lives on that server. So the window really is https://gupzy.com/ (Firebase / Google sign-in see the normal Gupzy origin)
   while all other traffic, including the Google sign-in pages, goes straight to the internet untouched. */
const { app, BrowserWindow, session, shell, Menu } = require('electron');
const path = require('path');
const fs = require('fs');
const https = require('https');

const WEB = path.join(__dirname, 'web');
const HOST = 'gupzy.com';
const PORT = 47653;
const GOOGLE = /(^|\.)(google\.com|googleapis\.com|gstatic\.com|firebaseapp\.com)$/;
// Google refuses sign-in in a browser that says "Electron": use a plain Chrome user agent
const UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36 GupzyAdminApp';

const spki = fs.readFileSync(path.join(__dirname, 'cert', 'spki.txt'), 'utf8').trim();
app.commandLine.appendSwitch('host-resolver-rules', 'MAP ' + HOST + ' 127.0.0.1:' + PORT);
app.commandLine.appendSwitch('ignore-certificate-errors-spki-list', spki);

const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'application/javascript', '.json': 'application/json', '.png': 'image/png', '.ico': 'image/x-icon', '.css': 'text/css' };

/* Anything that is not bundled (for example Google sign-in's /__/auth/handler on gupzy.com) is fetched from the real gupzy.com.
   Node's own network stack is used here, so it is NOT affected by the "gupzy.com -> this PC" mapping. */
function proxyToRealSite(req, res) {
  const headers = Object.assign({}, req.headers); headers.host = HOST; delete headers.connection;
  const up = https.request({ hostname: HOST, port: 443, path: req.url, method: req.method, headers }, (r) => {
    res.writeHead(r.statusCode || 502, r.headers); r.pipe(res);
  });
  up.on('error', () => { try { res.writeHead(502, { 'Content-Type': 'text/plain' }); res.end('Cannot reach gupzy.com (check your internet)'); } catch (e) {} });
  req.pipe(up);
}
function startServer() {
  const opts = { key: fs.readFileSync(path.join(__dirname, 'cert', 'key.pem')), cert: fs.readFileSync(path.join(__dirname, 'cert', 'cert.pem')) };
  return new Promise((resolve) => {
    https.createServer(opts, (req, res) => {
      let p = decodeURIComponent((req.url || '/').split('?')[0]); if (p === '/' || p === '') p = '/index.html';
      const f = path.normalize(path.join(WEB, p));
      if (!f.startsWith(WEB) || !fs.existsSync(f) || !fs.statSync(f).isFile()) { return proxyToRealSite(req, res); }
      res.writeHead(200, { 'Content-Type': MIME[path.extname(f).toLowerCase()] || 'application/octet-stream', 'Cache-Control': 'no-store' });
      fs.createReadStream(f).pipe(res);
    }).listen(PORT, '127.0.0.1', resolve);
  });
}

if (!app.requestSingleInstanceLock()) { app.quit(); }

function createWindow() {
  const win = new BrowserWindow({
    width: 1280, height: 860, minWidth: 900, minHeight: 600,
    backgroundColor: '#07050F', title: 'Gupzy Admin', icon: path.join(__dirname, 'icon.png'),
    webPreferences: { contextIsolation: true, nodeIntegration: false, sandbox: true, backgroundThrottling: false }
  });
  Menu.setApplicationMenu(null);
  win.webContents.setUserAgent(UA);
  win.on('page-title-updated', (e) => { e.preventDefault(); win.setTitle('Gupzy Admin'); });
  // Google sign-in popup stays in the app; every other link opens in the normal browser
  win.webContents.setWindowOpenHandler(({ url }) => {
    let h = ''; try { h = new URL(url).hostname; } catch (e) {}
    if (GOOGLE.test(h) || h === HOST) {
      return { action: 'allow', overrideBrowserWindowOptions: { width: 520, height: 700, autoHideMenuBar: true } };
    }
    shell.openExternal(url); return { action: 'deny' };
  });
  win.webContents.on('did-create-window', (child) => { child.webContents.setUserAgent(UA); });
  win.webContents.on('will-navigate', (e, url) => {
    let h = ''; try { h = new URL(url).hostname; } catch (er) {}
    if (h !== HOST && !GOOGLE.test(h)) { e.preventDefault(); shell.openExternal(url); }
  });
  win.loadURL('https://' + HOST + '/');
}

app.whenReady().then(async () => {
  session.defaultSession.setUserAgent(UA);
  await startServer();
  createWindow();
  app.on('activate', () => { if (BrowserWindow.getAllWindows().length === 0) createWindow(); });
});
app.on('second-instance', () => { const w = BrowserWindow.getAllWindows()[0]; if (w) { if (w.isMinimized()) w.restore(); w.focus(); } });
app.on('window-all-closed', () => { if (process.platform !== 'darwin') app.quit(); });
