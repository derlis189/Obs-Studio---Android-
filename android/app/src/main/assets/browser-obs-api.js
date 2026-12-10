// SPDX-License-Identifier: GPL-2.0-or-later
(() => {
  if (window.obsstudio || !window.ObsBrowserHost || window.top !== window) return;
  let nextId = 0, snapshot, active = true;
  const pending = new Map();
  window.ObsBrowserHost.onmessage = event => {
    try {
      const response = JSON.parse(event.data), entry = pending.get(response.id);
      if (!entry) return;
      pending.delete(response.id); clearTimeout(entry.timeout); entry.callback(response.data);
    } catch (_) {}
  };
  function query(callback) {
    if (typeof callback !== 'function' || pending.size >= 16) return;
    const id = ++nextId;
    pending.set(id, {callback, timeout: setTimeout(() => pending.delete(id), 5000)});
    window.ObsBrowserHost.postMessage(JSON.stringify({id}));
  }
  const api = {
    pluginVersion: '2.26.0-android',
    getControlLevel: cb => { if (typeof cb === 'function') cb(2); },
    getStatus: cb => query(data => cb(data.status)),
    getCurrentScene: cb => query(data => cb(data.scene)),
    getScenes: cb => query(data => cb(data.scenes)),
    getCurrentTransition: cb => query(data => cb(data.transition)),
    getTransitions: cb => query(data => cb(data.transition ? [data.transition] : []))
  };
  Object.defineProperty(window, 'obsstudio', {value: Object.freeze(api), configurable: false});
  const emit = (name, detail) => window.dispatchEvent(new CustomEvent(name, {detail}));
  window.__obsSourceState = value => {
    active = !!value;
    emit('obsSourceVisibleChanged', {visible: active}); emit('obsSourceActiveChanged', {active});
  };
  const timer = setInterval(() => {
    if (!active) return;
    query(data => {
      if (snapshot) {
        if (snapshot.scene.name !== data.scene.name) emit('obsSceneChanged', data.scene);
        if (JSON.stringify(snapshot.scenes) !== JSON.stringify(data.scenes)) emit('obsSceneListChanged', {scenes: data.scenes});
        for (const [key, started, stopped] of [['streaming', 'obsStreamingStarted', 'obsStreamingStopped'], ['recording', 'obsRecordingStarted', 'obsRecordingStopped']])
          if (snapshot.status[key] !== data.status[key]) emit(data.status[key] ? started : stopped, {});
      }
      snapshot = data;
    });
  }, 1000);
  window.addEventListener('pagehide', () => { clearInterval(timer); for (const entry of pending.values()) clearTimeout(entry.timeout); pending.clear(); }, {once: true});
})();
