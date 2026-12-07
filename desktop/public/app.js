import { CameraPlayer } from './player.js';
import { VirtualCameraSender } from './virtual-camera.js';
import { renderQrSvg } from './qr.js';
import { t, translate, toggleLanguage } from './i18n.js';

const $ = id => document.getElementById(id);

let bootstrap = null;
let connected = false;
let transport = 'usb';
let cameras = [];
let status = null;
let network = null;
let virtual = {};
let components = {};
let iosInfo = { active: false, ips: [], url: '', token: '', port: 0, connected: false };
let iosLoading = false;
let pauseOnLock = true;
let previewEnabled = true;
let backgroundAvailable = false;
let busy = false;
let hasFrame = false;
let player = null;
let sender = null;
let toastTimer = null;
let focusTimer = null;
let scanTimer = null;
let scanning = false;
let lastMicDevice = 'default';
let lastUsbDevices = [];
let lastWifiDevices = [];
let lastDeviceSignature = '';

const selectedCamera = () => cameras.find(c => c.id === $('camera').value);

function toast(message, error = false) {
  if (error && document.querySelector('dialog[open]')) {
    if (message === 'Close OBS Studio first.') {
      message = t('Close OBS Studio completely, then try installing the plug-in again.', 'Zárd be teljesen az OBS Studiót, majd próbáld újra a bővítmény telepítését.');
    }
    $('errorMessage').textContent = message;
    if (!$('errorDialog').open) $('errorDialog').showModal();
    $('closeError').focus();
    return;
  }
  const el = $('toast');
  el.textContent = message;
  el.classList.toggle('error', error);
  el.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { el.hidden = true; }, error ? 9000 : 4000);
}

async function api(endpoint, body = {}) {
  const response = await fetch('/api/' + endpoint, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', 'X-DroidVideo-Token': bootstrap.token },
    body: JSON.stringify(body)
  });
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || 'Request failed');
  return result;
}

async function action(callback) {
  if (busy) return;
  busy = true;
  render();
  try { await callback(); }
  catch (e) { toast(e.message, true); }
  finally { busy = false; render(); }
}

function setOptions(select, items, placeholder = t('Not available', 'Nem elérhető')) {
  select.replaceChildren();
  if (!items.length) select.add(new Option(placeholder, ''));
  for (const item of items) {
    const option = new Option(item.label, item.id);
    option.disabled = Array.isArray(item.modes) && !item.modes.length;
    select.add(option);
  }
}

function loadModes(preferred) {
  const camera = selectedCamera();
  setOptions($('mode'), camera?.modes || []);
  if (camera?.modes.some(m => m.id === preferred)) $('mode').value = preferred;
  else if (camera?.modes.some(m => m.id === '1920x1080@60')) $('mode').value = '1920x1080@60';
  else if (camera?.modes.some(m => m.id === '1920x1080@30')) $('mode').value = '1920x1080@30';
  $('zoom').min = camera?.minZoom ?? 1;
  $('zoom').max = camera?.maxZoom ?? 1;
  $('exposure').min = camera?.exposureMin ?? 0;
  $('exposure').max = camera?.exposureMax ?? 0;
  updateValues();
}

function updateValues() {
  $('zoomValue').textContent = Number($('zoom').value).toFixed(2) + '×';
  $('exposureValue').textContent = $('exposure').value;
}

function setBadge(el, ok, warn, okText, warnText, offText) {
  el.classList.remove('ok', 'warn');
  if (ok) { el.classList.add('ok'); el.textContent = okText; }
  else if (warn) { el.classList.add('warn'); el.textContent = warnText; }
  else { el.textContent = offText; }
}

function formatPinValue(raw) {
  const digits = String(raw || '').replace(/\D+/g, '').slice(0, 6);
  return digits.length > 3 ? `${digits.slice(0, 3)} ${digits.slice(3)}` : digits;
}

function attachPinFormatter(input) {
  const format = () => {
    const start = input.selectionStart ?? input.value.length;
    const digitsBefore = input.value.slice(0, start).replace(/\D+/g, '').length;
    const formatted = formatPinValue(input.value);
    if (input.value !== formatted) {
      input.value = formatted;
      const pos = digitsBefore > 3 ? digitsBefore + 1 : digitsBefore;
      try { input.setSelectionRange(pos, pos); } catch {}
    }
  };
  input.addEventListener('input', format);
  input.addEventListener('keydown', e => {
    if (e.key === 'Backspace' && input.selectionStart === 4 && input.selectionEnd === 4 && input.value[3] === ' ') {
      e.preventDefault();
      input.value = formatPinValue(input.value.slice(0, 2) + input.value.slice(4));
      try { input.setSelectionRange(2, 2); } catch {}
    }
  });
}

function renderDevices(force = false) {
  const sig = JSON.stringify({ usb: lastUsbDevices, wifi: lastWifiDevices, lang: document.documentElement.lang, busy });
  if (!force && sig === lastDeviceSignature) return;
  lastDeviceSignature = sig;

  const box = $('deviceCards');
  // Preserve typed PINs across 2-second scans
  const savedPins = new Map();
  for (const inp of box.querySelectorAll('input[data-wifi-ip]')) savedPins.set(inp.dataset.wifiIp, inp.value);

  box.replaceChildren();

  for (const d of lastUsbDevices) {
    const row = document.createElement('div');
    const unauthorized = d.state !== 'device';
    const needsApp = d.state === 'device' && d.appInstalled === false;
    row.className = 'device-row ' + (unauthorized ? 'warn' : 'ready');

    const meta = document.createElement('div');
    meta.className = 'device-meta';
    const title = document.createElement('strong');
    title.textContent = `${d.model} · USB`;
    const note = document.createElement('span');
    note.className = 'muted-text';
    if (unauthorized) {
      note.textContent = t(
        'Unlock your phone, tick “Always allow”, and tap Allow on the USB debugging prompt.',
        'Nyisd fel a telefonod, pipáld ki a „Mindig” mezőt, és koppints az Engedélyezésre.'
      );
    } else if (needsApp) {
      note.textContent = t(
        'DroidVideo is not installed on this phone yet. Click Install to send and open it automatically.',
        'A DroidVideo még nincs ezen a telefonon. Kattints a Telepítésre — magától felrakja és megnyitja.'
      );
    } else {
      note.textContent = t('Ready to stream video and microphone over USB.', 'Kész — kép és mikrofon USB-n.');
    }
    meta.append(title, note);

    const actions = document.createElement('div');
    actions.className = 'device-actions';
    if (needsApp) {
      const installBtn = document.createElement('button');
      installBtn.type = 'button';
      installBtn.className = 'btn primary';
      installBtn.disabled = busy;
      installBtn.textContent = t('Install phone app (1 click)', 'Telefonos app telepítése (1 kattintás)');
      installBtn.addEventListener('click', () => installOnPhone(d.serial));
      actions.append(installBtn);
    } else if (!unauthorized) {
      const connectBtn = document.createElement('button');
      connectBtn.type = 'button';
      connectBtn.className = 'btn primary';
      connectBtn.disabled = busy;
      connectBtn.textContent = t('Connect & Start', 'Csatlakozás és indítás');
      connectBtn.addEventListener('click', () => connectUsb(d.serial, true));
      actions.append(connectBtn);
    }
    row.append(meta, actions);
    box.append(row);
  }

  for (const w of lastWifiDevices) {
    const row = document.createElement('div');
    row.className = 'device-row ready';
    const meta = document.createElement('div');
    meta.className = 'device-meta';
    const title = document.createElement('strong');
    title.textContent = `${w.name} · Wi-Fi (${w.ip})`;
    const note = document.createElement('span');
    note.className = 'muted-text';
    note.textContent = t('Enter the 6-digit code shown on your phone.', 'Írd be a telefonon látható 6 jegyű kódot.');
    meta.append(title, note);

    const actions = document.createElement('div');
    actions.className = 'device-actions';
    const pinInput = document.createElement('input');
    pinInput.type = 'text';
    pinInput.inputMode = 'numeric';
    pinInput.maxLength = 9;
    pinInput.className = 'pin-input';
    pinInput.dataset.wifiIp = w.ip;
    pinInput.placeholder = '123 456';
    pinInput.setAttribute('aria-label', t('6-digit pairing code', '6 jegyű párosítási kód'));
    pinInput.value = formatPinValue(savedPins.get(w.ip) || '');
    attachPinFormatter(pinInput);
    const connectBtn = document.createElement('button');
    connectBtn.type = 'button';
    connectBtn.className = 'btn primary';
    connectBtn.disabled = busy;
    connectBtn.textContent = t('Connect', 'Csatlakozás');
    const doConnect = () => connectWifiPin(w.ip, pinInput.value, w.fingerprint);
    connectBtn.addEventListener('click', doConnect);
    pinInput.addEventListener('keydown', e => { if (e.key === 'Enter') doConnect(); });
    actions.append(pinInput, connectBtn);
    row.append(meta, actions);
    box.append(row);
  }

  if (!lastUsbDevices.length && !lastWifiDevices.length) {
    const empty = document.createElement('div');
    empty.className = 'device-row';
    const meta = document.createElement('div');
    meta.className = 'device-meta';
    const title = document.createElement('strong');
    title.textContent = t('Waiting for your phone…', 'Várakozás a telefonra…');
    const note = document.createElement('span');
    note.className = 'muted-text';
    note.textContent = t(
      'Plug in a USB data cable (with USB debugging enabled) or turn on Wi-Fi camera in the phone app. DroidVideo detects it automatically.',
      'Dugd be USB-adatkábellel (bekapcsolt USB-hibakereséssel), vagy kapcsold be a Wi-Fi kamerát a telefonon — itt magától megjelenik.'
    );
    meta.append(title, note);
    empty.append(meta);
    box.append(empty);
  }
}

function renderIosQr() {
  const ipSelect = $('iosIpSelect');
  const ips = iosInfo?.ips || [];
  const prev = ipSelect.value;
  ipSelect.replaceChildren();
  for (const item of ips) {
    ipSelect.add(new Option(`${item.ip} (${item.name})`, item.ip));
  }
  if (ips.some(i => i.ip === prev)) ipSelect.value = prev;
  const chosenIp = ipSelect.value || ips[0]?.ip || '127.0.0.1';
  const url = iosInfo?.active && iosInfo.port && iosInfo.token
    ? `https://${chosenIp}:${iosInfo.port}/?t=${iosInfo.token}`
    : '';
  $('iosUrlText').textContent = url || t('Starting local HTTPS camera server…', 'Helyi HTTPS kameraszerver indítása…');
  if (url) {
    renderQrSvg($('iosQr'), url, t('QR code to open DroidVideo on iPhone or iPad', 'QR-kód a DroidVideo megnyitásához iPhone-on vagy iPaden'));
  }
}

async function openIosTab() {
  $('tabAndroid').classList.remove('active');
  $('tabAndroid').setAttribute('aria-selected', 'false');
  $('tabIos').classList.add('active');
  $('tabIos').setAttribute('aria-selected', 'true');
  $('androidPanel').hidden = true;
  $('iosPanel').hidden = false;
  if (!iosInfo?.active && !iosLoading) {
    iosLoading = true;
    try {
      iosInfo = await api('ios-start');
      renderIosQr();
    } catch (e) {
      toast(e.message, true);
    } finally {
      iosLoading = false;
    }
  } else {
    renderIosQr();
  }
}

function openAndroidTab() {
  $('tabIos').classList.remove('active');
  $('tabIos').setAttribute('aria-selected', 'false');
  $('tabAndroid').classList.add('active');
  $('tabAndroid').setAttribute('aria-selected', 'true');
  $('iosPanel').hidden = true;
  $('androidPanel').hidden = false;
  if (iosInfo?.active && !connected) {
    api('ios-stop').then(res => { iosInfo = res; }).catch(() => {});
  }
}

function sync(next) {
  const wasConnected = connected;
  previewEnabled = next.previewEnabled !== false;
  if (typeof next.pauseOnLock === 'boolean') pauseOnLock = next.pauseOnLock;
  if (next.ios) iosInfo = next.ios;
  backgroundAvailable = !!next.backgroundAvailable;
  if (!previewEnabled) hasFrame = false;
  connected = !!next.connected;
  transport = next.transport || transport;
  status = next.status;
  network = next.networkTest;
  virtual = next.virtualCamera || {};
  components = next.components || {};
  sender?.update(next);
  if (!connected || !['streaming', 'starting'].includes(status?.phase)) hasFrame = false;
  if (!wasConnected && connected && !cameras.length) {
    api('cameras').then(async res => {
      cameras = res.cameras || [];
      setOptions($('camera'), cameras);
      if (cameras.some(c => c.id === status?.cameraId)) $('camera').value = status.cameraId;
      loadModes(status?.mode);
      await refreshAudio();
      render();
    }).catch(() => {});
  }

  if (!busy && connected && status) {
    if (cameras.some(c => c.id === status.cameraId) && ['streaming', 'starting'].includes(status.phase)) {
      if ($('camera').value !== status.cameraId) {
        $('camera').value = status.cameraId;
        loadModes(status.mode);
      }
      if (document.activeElement !== $('mode')) $('mode').value = status.mode;
    }
    for (const name of ['zoom', 'exposure']) {
      if (document.activeElement !== $(name) && Number.isFinite(status[name])) $(name).value = status[name];
    }
    if (typeof status.torch === 'boolean') $('torch').checked = status.torch;
    if (typeof status.mirror === 'boolean') $('mirror').checked = status.mirror;
    if (typeof status.stabilization === 'boolean') $('stabilization').checked = status.stabilization;
    if (typeof status.phonePreviewEnabled === 'boolean') $('phonePreview').checked = status.phonePreviewEnabled;
    if (document.activeElement !== $('quality') && status.quality) $('quality').value = status.quality;
    if (document.activeElement !== $('whiteBalance') && status.whiteBalance) $('whiteBalance').value = status.whiteBalance;
    if (document.activeElement !== $('rotationOverride') && Number.isInteger(status.rotationOverride)) $('rotationOverride').value = String(status.rotationOverride);
    if (document.activeElement !== $('audio') && status.audioDevice) {
      $('audio').value = status.audioDevice;
      if (status.audioDevice !== 'off') lastMicDevice = status.audioDevice;
    }
    if (status.audioDevice) $('micToggle').checked = status.audioDevice !== 'off';
    if (document.activeElement !== $('audioMode') && status.audioMode) $('audioMode').value = status.audioMode;
    if (document.activeElement !== $('channels')) $('channels').value = String(status.audioChannels || 1);
    updateValues();
  }
  render();
}

function render() {
  const streaming = connected && status?.phase === 'streaming';
  const starting = connected && status?.phase === 'starting';
  const camera = selectedCamera();

  // Toggle Start View vs Live Studio View cleanly
  $('setupView').hidden = connected;
  $('studioView').hidden = !connected;
  $('disconnectTop').hidden = !connected;
  $('background').hidden = !connected || !backgroundAvailable;
  $('disconnectTop').disabled = busy;
  $('background').disabled = busy;

  $('connectionBadge').classList.toggle('connected', connected);
  const transportLabel = transport === 'ios' ? 'iPhone / iPad' : transport === 'wifi' ? 'Wi-Fi' : 'USB';
  const deviceLabel = status?.deviceName || transportLabel;
  $('connectionText').textContent = connected
    ? `${transportLabel} · ${deviceLabel}`
    : t('No phone connected', 'Nincs telefon');

  // Output badges (start screen + live view + setup dialog)
  const obsOk = !!components.obsInstalled;
  const obsUpd = !!components.obsUpdateRequired;
  const camOk = !!components.cameraInstalled;
  for (const el of [$('obsBadgeStart'), $('obsBadgeLive')]) {
    setBadge(el, obsOk, obsUpd, t('✓ Installed', '✓ Telepítve'), t('Update needed', 'Frissítés kell'), t('Not installed', 'Nincs telepítve'));
  }
  setBadge($('camBadgeStart'), camOk, false, t('✓ Installed', '✓ Telepítve'), '', t('Not installed', 'Nincs telepítve'));

  const obsBtnLabel = obsUpd ? t('Update plug-in', 'Bővítmény frissítése') : obsOk ? t('Reinstall', 'Újratelepítés') : t('Install', 'Telepítés');
  for (const btn of [$('setupObsStart'), $('setupObsLive'), $('setupObsModal')]) {
    btn.disabled = busy || !components.available;
    btn.textContent = obsBtnLabel;
  }
  for (const btn of [$('setupCamStart'), $('setupCamModal')]) {
    btn.disabled = busy || !components.available;
    btn.textContent = camOk ? t('Reinstall', 'Újratelepítés') : t('Install', 'Telepítés');
  }
  $('setupObsStatus').textContent = obsOk
    ? t('Installed. In OBS Studio, add Sources → + → DroidVideo Camera + Audio.', 'Telepítve. Az OBS-ben: Források → + → DroidVideo Camera + Audio.')
    : obsUpd
      ? t('An older OBS plug-in is installed. Close OBS and click Update.', 'Régi OBS-bővítmény van fent. Zárd be az OBS-t és frissítsd.')
      : t('Close OBS completely, then click Install.', 'Zárd be teljesen az OBS-t, majd kattints a Telepítésre.');
  $('setupCamStatus').textContent = camOk
    ? t('Installed. Choose “DroidVideo Camera” in Discord, Zoom, Teams, or your browser.', 'Telepítve. Válaszd a „DroidVideo Camera” eszközt Discordban, Zoomban vagy böngészőben.')
    : t('Installs the 64-bit DirectShow virtual camera for video call apps.', 'Telepíti a 64 bites virtuális kamerát videóhívó appokhoz.');

  // Live view controls
  $('live').hidden = !streaming || !hasFrame;
  $('empty').hidden = streaming && hasFrame;
  $('previewHeadline').textContent = !previewEnabled
    ? t('Preview paused (OBS & camera outputs continue)', 'Előnézet szünetel (az OBS és a virtuális kamera tovább fut)')
    : streaming
      ? t('Waiting for first video frame…', 'Várakozás az első képkockára…')
      : t('Phone connected — click Start video', 'Telefon csatlakozva — kattints az Élőkép indítására');
  $('previewHint').textContent = status?.error || '';
  $('previewToggle').disabled = busy;
  $('previewToggle').textContent = previewEnabled ? t('Pause preview', 'Előnézet szünet') : t('Resume preview', 'Előnézet be');
  $('rotateQuick').disabled = busy || !connected;

  $('statusDot').classList.toggle('active', streaming && hasFrame);
  $('streamState').textContent = status?.error
    || (!previewEnabled ? t('Preview paused · outputs active', 'Előnézet szünetel · kimenetek aktívak')
    : streaming ? t('Live · click picture to focus', 'Élő · kattints a képre a fókuszhoz')
    : t('Ready', 'Kész'));
  $('modeTag').textContent = streaming || starting ? (status.mode || '—') : (transport === 'wifi' ? 'Wi-Fi' : 'USB');
  $('fps').textContent = streaming ? `${(status.measuredFps || 0).toFixed(1)} fps` : '—';
  $('bitrate').textContent = streaming ? `${(status.mbps || 0).toFixed(1)} Mb/s` : '—';

  const batt = status?.batteryPct;
  $('battery').textContent = Number.isFinite(batt) && batt >= 0
    ? `${status.charging ? '⚡' : ''}${batt}% · ${(status.batteryTempC || 0).toFixed(0)}°C`
    : '';

  // Audio VU meter
  const vuPct = Math.round((status?.audio?.level || 0) * 100);
  const vuFill = $('vuFill');
  vuFill.style.setProperty('--vu', `${vuPct}%`);
  vuFill.style.setProperty('--vu-color', vuPct > 88 ? 'var(--danger)' : vuPct > 65 ? 'var(--warn)' : 'var(--accent)');

  // Virtual camera switch (never overwrite checked while an action is in flight)
  if (!busy) $('virtualSwitch').checked = !!virtual.enabled;
  $('virtualSwitch').disabled = busy || !connected;
  $('virtualStatus').textContent = virtual.error
    || (virtual.enabled
      ? (streaming
        ? t('Active — choose “DroidVideo Camera” in Discord, Zoom, Teams or browser.', 'Aktív — válaszd a „DroidVideo Camera” eszközt Discordban, Zoomban vagy böngészőben.')
        : t('Enabled — starts automatically with video.', 'Bekapcsolva — a videó indításakor automatikusan elindul.'))
      : t('Turn on to use DroidVideo Camera in Discord, Zoom, Teams or browser.', 'Kapcsold be, hogy a DroidVideo Camera megjelenjen Discordban, Zoomban vagy böngészőben.'));

  // Wi-Fi link measurement (only shown when connected over Wi-Fi)
  $('wifiToolsCard').hidden = !connected || transport !== 'wifi';
  $('measure').disabled = busy || streaming || starting;
  const recommended = network?.recommendedModes?.[$('camera').value];
  $('recommend').disabled = busy || streaming || starting || !recommended;
  $('networkResult').textContent = network
    ? `${network.minimumMbps.toFixed(1)} Mb/s · ${t('latency', 'késleltetés')} ${network.latencyMs.toFixed(0)} ms · ${t('recommended', 'ajánlott')}: ${recommended || t('too slow', 'túl lassú')}`
    : t('Stop video to measure your Wi-Fi speed and pick the safest resolution.', 'Állítsd le az adást a Wi-Fi méréshez és az ajánlott felbontáshoz.');

  // Inspector controls
  $('start').disabled = !connected || busy || starting || (!streaming && !$('mode').value);
  $('start').className = 'btn start-btn ' + (streaming ? 'danger' : 'primary');
  $('start').textContent = starting ? t('Starting…', 'Indítás…')
    : streaming ? t('■ Stop video', '■ Adás leállítása')
    : t('▶ Start video', '▶ Élőkép indítása');

  $('camera').disabled = !connected || busy || starting;
  $('mode').disabled = !connected || busy || starting || !camera?.modes.length;
  $('quality').disabled = !connected || busy;
  $('rotationOverride').disabled = !connected || busy;
  $('mirror').disabled = !connected || busy;
  $('stabilization').disabled = !connected || busy || !camera?.stabilization;
  $('phonePreview').disabled = !connected || busy || transport === 'ios';
  if (!busy) $('lockPause').checked = !!pauseOnLock;
  $('lockPause').disabled = busy;
  $('zoom').disabled = !streaming || busy || !(camera?.maxZoom > camera?.minZoom);
  $('exposure').disabled = !streaming || busy || !(camera?.exposureMax > camera?.exposureMin);
  $('whiteBalance').disabled = !connected || busy;
  $('autofocus').disabled = !streaming || busy || !camera?.focus;
  $('autofocus').textContent = status?.autofocus === false ? t('Locked → Auto', 'Rögzítve → Auto') : 'Auto';
  $('torch').disabled = !streaming || busy || !camera?.torch;

  const micOff = (status?.audioDevice || $('audio').value) === 'off';
  $('micToggle').disabled = busy || !connected;
  if (!busy) $('micToggle').checked = !micOff;
  for (const id of ['audio', 'audioMode', 'channels', 'refreshAudio']) $(id).disabled = busy || !connected || (micOff && id !== 'audio' && id !== 'refreshAudio');
  $('audioStatus').textContent = status?.audio?.error
    || (micOff
      ? t('Video-only mode — mic & audio encoder off for lower latency and higher video headroom.', 'Csak videó mód — mikrofon és hangkódoló leállítva a gyorsabb, kisebb késleltetésű videóhoz.')
      : status?.audio?.routed
        ? `${t('Active', 'Aktív')}: ${status.audio.routed}`
        : t('Phone microphone is active in OBS automatically.', 'A telefon mikrofonja automatikusan működik az OBS-ben.'));

  renderDevices(true);
}

async function scanDevices(showToastOnError = false) {
  if (scanning || connected) return;
  scanning = true;
  try {
    const result = await api('devices');
    lastUsbDevices = result.devices || [];
    lastWifiDevices = result.wifiDevices || [];
    renderDevices();
  } catch (e) {
    if (showToastOnError) toast(e.message, true);
  } finally {
    scanning = false;
  }
}

async function refreshAudio() {
  const result = await api('audio-inputs');
  setOptions($('audio'), result.devices.map(d => ({
    ...d,
    label: d.id === 'off' ? t('Off', 'Kikapcsolva')
      : d.id === 'default' ? t('System default microphone', 'Alapértelmezett mikrofon')
      : d.label
  })));
  $('audio').value = status?.audioDevice || 'default';
  $('audioMode').value = status?.audioMode || 'voice';
  $('channels').value = String(status?.audioChannels || 1);
}

async function finishConnect(result) {
  connected = true;
  transport = result.transport || 'usb';
  cameras = result.cameras || [];
  setOptions($('camera'), cameras);
  const current = await api('status');
  status = current.status;
  if (cameras.some(c => c.id === status?.cameraId)) $('camera').value = status.cameraId;
  loadModes(status?.mode);
  await refreshAudio();
  sync(current);
}

async function connectUsb(serial, autoStart = true) {
  await action(async () => {
    toast(t('Connecting to phone…', 'Csatlakozás a telefonhoz…'));
    const result = await api('connect', { serial, transport: 'usb', autoStart });
    await finishConnect(result);
    clearTimeout(toastTimer);
    $('toast').hidden = true;
  });
}

async function connectWifiPin(host, pin, fingerprint = null) {
  await action(async () => {
    const result = await api('connect', { transport: 'wifi', host, pin, fingerprint, autoStart: true });
    await finishConnect(result);
  });
}

async function connectWifiLink(pairingUrl) {
  await action(async () => {
    const result = await api('connect', { transport: 'wifi', pairingUrl, autoStart: true });
    await finishConnect(result);
  });
}

async function installOnPhone(serial) {
  await action(async () => {
    toast(t('Installing DroidVideo on your phone…', 'DroidVideo telepítése a telefonra…'));
    await api('install', { serial });
    toast(t('Installed and opened! Finish permissions on the phone, then click Connect.', 'Telepítve és megnyitva! Engedélyezd a kamerát a telefonon, majd kattints a Csatlakozásra.'));
    await scanDevices(false);
  });
}

async function startVideo() {
  hasFrame = false;
  status = await api('start', { cameraId: $('camera').value, mode: $('mode').value });
}

async function installComponent(endpoint, okMsg) {
  await action(async () => {
    components = await api(endpoint);
    toast(okMsg);
  });
}

function showFocusMarker(event) {
  const rect = $('video').getBoundingClientRect();
  const marker = $('focusMarker');
  marker.style.left = `${event.clientX - rect.left}px`;
  marker.style.top = `${event.clientY - rect.top}px`;
  marker.hidden = false;
  clearTimeout(focusTimer);
  focusTimer = setTimeout(() => { marker.hidden = true; }, 900);
}

// Fallback for <dialog closedby="any"> when native closedBy is absent
if (!('closedBy' in HTMLDialogElement.prototype)) {
  const outside = (e, dialog) => {
    const r = dialog.getBoundingClientRect();
    return e.clientX < r.left || e.clientX > r.right || e.clientY < r.top || e.clientY > r.bottom;
  };
  for (const dialog of document.querySelectorAll('dialog[closedby="any"]')) {
    let pressedOutside = false;
    dialog.addEventListener('pointerdown', e => { pressedOutside = outside(e, dialog); });
    dialog.addEventListener('pointerup', e => { if (pressedOutside && outside(e, dialog)) dialog.close(); });
  }
}

// Wire events
$('tabAndroid').addEventListener('click', openAndroidTab);
$('tabIos').addEventListener('click', openIosTab);
$('iosIpSelect').addEventListener('change', renderIosQr);
attachPinFormatter($('manualPin'));
$('manualPin').addEventListener('keydown', e => { if (e.key === 'Enter') connectWifiPin($('manualIp').value, $('manualPin').value); });
$('refresh').addEventListener('click', () => scanDevices(true));
$('manualPinConnect').addEventListener('click', () => connectWifiPin($('manualIp').value, $('manualPin').value));
$('linkConnect').addEventListener('click', () => connectWifiLink($('pairing').value.trim()));
$('saveAdb').addEventListener('click', () => action(async () => {
  await api('adb', { path: $('adbPath').value.trim() });
  toast(t('Custom ADB path saved.', 'Saját ADB útvonal mentve.'));
  await scanDevices(false);
}));

for (const id of ['openDownload', 'openDownloadModal']) {
  $(id).addEventListener('click', () => action(() => api('open-download')));
}
$('openSetup').addEventListener('click', () => $('setupDialog').showModal());
$('background').addEventListener('click', () => action(async () => sync(await api('background'))));
$('disconnectTop').addEventListener('click', () => action(async () => {
  await api('disconnect');
  cameras = [];
  sync(await api('status'));
  scanDevices(false);
}));
$('language').addEventListener('click', () => {
  toggleLanguage();
  render();
  if (connected) action(refreshAudio);
});
$('licenses').addEventListener('click', () => action(() => api('licenses')));

for (const id of ['setupObsStart', 'setupObsLive', 'setupObsModal']) {
  $(id).addEventListener('click', () => installComponent('setup-obs', t('OBS plug-in ready! Reopen OBS and add DroidVideo Camera + Audio.', 'OBS-bővítmény kész! Nyisd újra az OBS-t: Források → + → DroidVideo Camera + Audio.')));
}
for (const id of ['setupCamStart', 'setupCamModal']) {
  $(id).addEventListener('click', () => installComponent('setup-camera', t('Windows virtual camera installed! Choose “DroidVideo Camera” in your video app.', 'Windows virtuális kamera telepítve! Válaszd a „DroidVideo Camera” eszközt.')));
}

$('virtualSwitch').addEventListener('change', () => {
  const want = $('virtualSwitch').checked;
  action(async () => {
    virtual = await api('virtual-camera', { enabled: want });
    sender.update({ ...await api('status'), virtualCamera: virtual });
  });
});
$('previewToggle').addEventListener('click', () => action(async () => sync(await api('preview', { enabled: !previewEnabled }))));
$('rotateQuick').addEventListener('click', () => {
  const cur = Number.isInteger(status?.rotationOverride) && status.rotationOverride >= 0 ? status.rotationOverride : (status?.rotation || 0);
  const next = (cur + 90) % 360;
  action(async () => { status = await api('control', { rotationOverride: next }); });
});
$('gridToggle').addEventListener('click', () => {
  const on = $('gridOverlay').hidden;
  $('gridOverlay').hidden = !on;
  $('gridToggle').setAttribute('aria-pressed', String(on));
});

$('start').addEventListener('click', () => action(async () => {
  if (status?.phase === 'streaming') { status = await api('stop'); hasFrame = false; }
  else await startVideo();
}));
$('camera').addEventListener('change', () => {
  loadModes($('mode').value);
  if (status?.phase === 'streaming') action(startVideo);
  render();
});
$('mode').addEventListener('change', () => { if (status?.phase === 'streaming') action(startVideo); });
$('quality').addEventListener('change', () => { const v = $('quality').value; action(async () => { status = await api('control', { quality: v }); }); });
$('rotationOverride').addEventListener('change', () => { const v = Number($('rotationOverride').value); action(async () => { status = await api('control', { rotationOverride: v }); }); });
$('mirror').addEventListener('change', () => { const v = $('mirror').checked; action(async () => { status = await api('control', { mirror: v }); }); });
$('stabilization').addEventListener('change', () => { const v = $('stabilization').checked; action(async () => { status = await api('control', { stabilization: v }); }); });
$('phonePreview').addEventListener('change', () => { const v = $('phonePreview').checked; action(async () => { status = await api('control', { phonePreview: v }); }); });
$('lockPause').addEventListener('change', () => { const v = $('lockPause').checked; action(async () => sync(await api('lock-pause', { enabled: v }))); });
$('whiteBalance').addEventListener('change', () => { const v = $('whiteBalance').value; action(async () => { status = await api('control', { whiteBalance: v }); }); });
$('torch').addEventListener('change', () => { const v = $('torch').checked; action(async () => { status = await api('control', { torch: v }); }); });
$('autofocus').addEventListener('click', () => action(async () => { status = await api('control', { autofocus: true }); }));

for (const name of ['zoom', 'exposure']) {
  $(name).addEventListener('input', updateValues);
  $(name).addEventListener('change', () => action(async () => { status = await api('control', { [name]: Number($(name).value) }); }));
}

$('video').addEventListener('click', event => {
  if (status?.phase !== 'streaming' || !selectedCamera()?.focus) return;
  const rect = $('video').getBoundingClientRect();
  const scale = Math.min(rect.width / $('video').width, rect.height / $('video').height);
  const w = $('video').width * scale, h = $('video').height * scale;
  let x = (event.clientX - rect.left - (rect.width - w) / 2) / w;
  let y = (event.clientY - rect.top - (rect.height - h) / 2) / h;
  if (x < 0 || x > 1 || y < 0 || y > 1) return;
  showFocusMarker(event);
  if (status.mirror) x = 1 - x;
  const rotation = status.rotation || 0;
  if (rotation === 90) [x, y] = [y, 1 - x];
  else if (rotation === 180) [x, y] = [1 - x, 1 - y];
  else if (rotation === 270) [x, y] = [1 - y, x];
  action(async () => { status = await api('control', { focusX: x, focusY: y }); });
});

$('micToggle').addEventListener('change', () => {
  const enable = $('micToggle').checked;
  const device = enable ? (lastMicDevice && lastMicDevice !== 'off' ? lastMicDevice : 'default') : 'off';
  action(async () => {
    await api('audio', { device, mode: $('audioMode').value, channels: Number($('channels').value) });
    status = (await api('status')).status;
  });
});

for (const id of ['audio', 'audioMode', 'channels']) {
  $(id).addEventListener('change', () => {
    const device = $('audio').value;
    if (device && device !== 'off') lastMicDevice = device;
    const mode = $('audioMode').value;
    const channels = Number($('channels').value);
    action(async () => {
      await api('audio', { device, mode, channels });
      status = (await api('status')).status;
    });
  });
}
$('refreshAudio').addEventListener('click', () => action(refreshAudio));

$('measure').addEventListener('click', () => action(async () => {
  network = await api('measure');
  const id = network.recommendedModes?.[$('camera').value];
  if (id) { $('mode').value = id; toast(t('Recommended quality selected: ', 'Ajánlott minőség kiválasztva: ') + id); }
  else toast(t('Wi-Fi is too slow for the supported modes. Try USB or move closer to the router.', 'A Wi-Fi túl lassú. Próbálj USB-t vagy menj közelebb a routerhez.'), true);
}));
$('recommend').addEventListener('click', () => {
  const id = network?.recommendedModes?.[$('camera').value];
  if (id) $('mode').value = id;
});

async function init() {
  translate();
  bootstrap = await fetch('/api/bootstrap').then(r => r.json());
  const apkUrl = bootstrap.apkDownloadUrl || 'https://github.com/devkos1/droidvideo/releases/latest';
  renderQrSvg($('apkQr'), apkUrl, t('QR code to download DroidVideo Android app', 'QR-kód a DroidVideo Android app letöltéséhez'));
  renderQrSvg($('apkQrModal'), apkUrl, t('QR code to download DroidVideo Android app', 'QR-kód a DroidVideo Android app letöltéséhez'));

  sender = new VirtualCameraSender(bootstrap.token, message => toast(message, true));
  const initial = await api('status');
  if (initial.connected) {
    cameras = (await api('cameras')).cameras;
    setOptions($('camera'), cameras);
    if (cameras.some(c => c.id === initial.status?.cameraId)) $('camera').value = initial.status.cameraId;
    loadModes(initial.status?.mode);
    status = initial.status;
    await refreshAudio();
  }
  sync(initial);

  player = new CameraPlayer($('video'), {
    token: bootstrap.token,
    onVideoFrame: frame => sender.send(frame),
    onFrame: () => { if (!hasFrame) { hasFrame = true; render(); } },
    onState: sync,
    onError: e => toast(e, true)
  });

  await scanDevices(false);
  scanTimer = setInterval(() => scanDevices(false), 2000);
  window.addEventListener('beforeunload', () => {
    clearInterval(scanTimer);
    player?.close();
    sender?.close();
  });
}

init().catch(e => toast(e.message, true));
