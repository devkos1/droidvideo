'use strict';
const { app, BrowserWindow, dialog, shell, Tray, Menu, powerMonitor } = require('electron');
const path = require('node:path');
const { startServer } = require('./server.cjs');
const { Components } = require('./lib/components.cjs');
let backend, window, tray, quitting = false;
let lastTraySig = '';

function showWindow() {
  if (!window) return;
  window.show();
  if (window.isMinimized()) window.restore();
  window.focus();
  backend?.setPreview(true);
}

function updateTrayMenu(snap) {
  if (!tray) return;
  const connected = !!snap?.connected;
  const streaming = connected && ['streaming', 'starting'].includes(snap?.status?.phase);
  const sig = `${connected}:${streaming}`;
  if (sig === lastTraySig) return;
  lastTraySig = sig;
  const items = [{ label: 'Show DroidVideo', click: showWindow }];
  if (connected) {
    items.push({
      label: streaming ? 'Stop camera' : 'Start camera',
      click: () => backend?.toggleStream?.()
    });
  }
  items.push({ type: 'separator' }, { label: 'Quit DroidVideo', click: () => app.quit() });
  tray.setContextMenu(Menu.buildFromTemplate(items));
  tray.setToolTip(streaming ? 'DroidVideo — Live camera active' : 'DroidVideo — ready in background');
}

if (!app.requestSingleInstanceLock()) app.quit();
else {
  app.whenReady().then(async () => {
    app.setAppUserModelId('hu.droidvideo.desktop');
    try {
      const resourceRoot = app.isPackaged ? process.resourcesPath : path.resolve(__dirname, '../.build-deps/bundle');
      const isWin = process.platform === 'win32';
      const appIcon = path.join(__dirname, 'public', isWin ? 'icon.ico' : 'icon.png');
      const components = new Components(path.join(resourceRoot, 'native'), {
        linuxScript: app.isPackaged ? path.join(resourceRoot, 'linux', 'install-v4l2loopback.sh') : path.resolve(__dirname, '../linux/install-v4l2loopback.sh'),
        chooseObsRoot: async () => {
          const choice = await dialog.showOpenDialog({ title: 'Choose the OBS Studio folder', properties: ['openDirectory'] });
          return choice.canceled ? null : choice.filePaths[0];
        }
      });
      await components.refresh();
      backend = await startServer({
        components,
        onStateChange: updateTrayMenu,
        enterBackground: () => window?.hide(),
        openLicenses: () => shell.openPath(path.join(resourceRoot, 'licenses')),
        openDownload: () => shell.openExternal('https://github.com/devkos1/droidvideo/releases/latest'),
        adbPath: isWin ? path.join(resourceRoot, 'platform-tools', 'adb.exe') : '',
        nativePath: path.join(resourceRoot, 'native'),
        apkPath: app.isPackaged ? path.join(resourceRoot, 'DroidVideo.apk') : undefined
      });
      window = new BrowserWindow({
        width: 1380, height: 900, minWidth: 1050, minHeight: 720, backgroundColor: '#101418',
        title: 'DroidVideo', icon: appIcon, autoHideMenuBar: true,
        webPreferences: { nodeIntegration: false, contextIsolation: true, sandbox: true, backgroundThrottling: false }
      });
      window.webContents.setWindowOpenHandler(() => ({ action: 'deny' }));
      window.webContents.on('will-navigate', (event, url) => { if (url !== backend.url + '/') event.preventDefault(); });
      await window.loadURL(backend.url);
      try {
        tray = new Tray(appIcon);
        updateTrayMenu({});
        tray.on('double-click', showWindow);
      } catch {}
      app.on('second-instance', showWindow);
      powerMonitor.on('lock-screen', () => { backend?.stopStreamingOnLock?.(); });
    } catch (e) { dialog.showErrorBox('DroidVideo – startup error', e.message); app.quit(); }
  });
  app.on('window-all-closed', () => app.quit());
  app.on('before-quit', event => {
    if (backend && !quitting) { event.preventDefault(); quitting = true; backend.close().finally(() => app.quit()); }
  });
}
