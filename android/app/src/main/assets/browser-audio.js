// SPDX-License-Identifier: GPL-2.0-or-later
// Opt-in, per-page Web Audio capture. Normal origin/CORS restrictions apply.
(() => {
  if (window.__obsAudioCapture || (!window.ObsPageAudio && !window.ObsPageAudioBin)) return;
  const AudioCtx = window.AudioContext || window.webkitAudioContext;
  if (!AudioCtx) return;
  const context = new AudioCtx({sampleRate: 48000});
  const mix = context.createGain();
  const hooked = new Map();
  const elementSources = new WeakMap();
  let processor;
  let binBuf = null;
  let binView = null;
  function send(channels) {
    const n = channels[0].length;
    if (window.ObsPageAudioBin && typeof window.ObsPageAudioBin.postMessage === 'function') {
      const byteLen = 8 + n * 4;
      if (!binBuf || binBuf.byteLength !== byteLen) {
        binBuf = new ArrayBuffer(byteLen);
        binView = new DataView(binBuf);
      }
      binView.setInt32(0, context.sampleRate, true);
      binView.setInt32(4, 2, true);
      for (let i = 0; i < n; ++i) for (let ch = 0; ch < 2; ++ch) {
        const value = Math.max(-1, Math.min(1, channels[ch][i] || 0));
        binView.setInt16(8 + (i * 2 + ch) * 2, Math.round(value * (value < 0 ? 32768 : 32767)), true);
      }
      window.ObsPageAudioBin.postMessage(binBuf);
      return;
    }
    if (!window.ObsPageAudio) return;
    const pcm = new Uint8Array(n * 4);
    const view = new DataView(pcm.buffer);
    for (let i = 0; i < n; ++i) for (let ch = 0; ch < 2; ++ch) {
      const value = Math.max(-1, Math.min(1, channels[ch][i] || 0));
      view.setInt16((i * 2 + ch) * 2, Math.round(value * (value < 0 ? 32768 : 32767)), true);
    }
    let binary = '';
    for (let i = 0; i < pcm.length; ++i) binary += String.fromCharCode(pcm[i]);
    window.ObsPageAudio.pcm(btoa(binary), context.sampleRate, 2);
  }
  // One mixed stream per page. Worklet output is silent; monitoring belongs to OBS.
  function fallbackProcessor() {
    processor = context.createScriptProcessor(1024, 2, 2);
    processor.onaudioprocess = event => {
      const input = event.inputBuffer;
      send([input.getChannelData(0), input.getChannelData(Math.min(1, input.numberOfChannels - 1))]);
    };
    mix.connect(processor); processor.connect(context.destination);
  }
  if (context.audioWorklet && window.AudioWorkletNode) {
    const code = `class ObsPCM extends AudioWorkletProcessor {
      constructor() { super(); this.left = new Float32Array(1024); this.right = new Float32Array(1024); this.offset = 0; }
      process(inputs) {
        const channels = inputs[0]; if (!channels || !channels[0]) return true;
        const left = channels[0], right = channels[1] || left;
        for (let i = 0; i < left.length; ++i) {
          this.left[this.offset] = left[i]; this.right[this.offset++] = right[i];
          if (this.offset === 1024) {
            this.port.postMessage([this.left, this.right], [this.left.buffer, this.right.buffer]);
            this.left = new Float32Array(1024); this.right = new Float32Array(1024); this.offset = 0;
          }
        }
        return true;
      }
    } registerProcessor('obs-pcm-v2', ObsPCM);`;
    const url = URL.createObjectURL(new Blob([code], {type: 'application/javascript'}));
    context.audioWorklet.addModule(url).then(() => {
      processor = new window.AudioWorkletNode(context, 'obs-pcm-v2', {numberOfInputs: 1, numberOfOutputs: 1, outputChannelCount: [2]});
      processor.port.onmessage = event => send(event.data);
      mix.connect(processor); processor.connect(context.destination);
    }).catch(fallbackProcessor).finally(() => URL.revokeObjectURL(url));
  } else fallbackProcessor();
  // Redirect Web Audio destinations from page-owned contexts to OBS, retaining
  // normal graph connections and disconnect(destination) semantics.
  if (window.AudioNode) {
    const connect = window.AudioNode.prototype.connect, disconnect = window.AudioNode.prototype.disconnect;
    const destinations = new WeakMap();
    function destination(ctx) {
      let sink = destinations.get(ctx);
      if (!sink) {
        sink = ctx.createMediaStreamDestination(); destinations.set(ctx, sink);
        const source = context.createMediaStreamSource(sink.stream); connect.call(source, mix);
      }
      return sink;
    }
    window.AudioNode.prototype.connect = function(target, ...args) {
      if (this.context && this.context !== context && target === this.context.destination) {
        connect.call(this, destination(this.context), ...args); context.resume().catch(() => {}); return target;
      }
      return connect.call(this, target, ...args);
    };
    window.AudioNode.prototype.disconnect = function(target, ...args) {
      if (this.context && this.context !== context && target === this.context.destination && destinations.has(this.context))
        return disconnect.call(this, destinations.get(this.context), ...args);
      return arguments.length ? disconnect.call(this, target, ...args) : disconnect.call(this);
    };
  }
  const detachedPlayers = new WeakSet();
  function detach(element) {
    const entry = hooked.get(element);
    if (!entry) return;
    for (const event of ['volumechange', 'play', 'pause']) element.removeEventListener(event, entry.update);
    element.removeEventListener('emptied', entry.onEmptied);
    try { entry.source.disconnect(); entry.gain.disconnect(); } catch (_) {}
    hooked.delete(element);
  }
  function attach(element) {
    if (hooked.has(element)) return;
    try {
      let source;
      const stream = element.srcObject;
      if (stream && stream.getAudioTracks && stream.getAudioTracks().length) {
        source = context.createMediaStreamSource(new MediaStream(stream.getAudioTracks()));
      } else {
        // Avoid taking ownership of a cross-origin media element: the spec would
        // replace its playback with silence unless the resource opted into CORS.
        const url = new URL(element.currentSrc || element.src || '', location.href);
        if (!element.currentSrc && !element.src) return;
        if (url.origin !== location.origin && url.protocol !== 'blob:' && url.protocol !== 'data:' && !element.crossOrigin) return;
        source = elementSources.get(element);
        if (!source) { source = context.createMediaElementSource(element); elementSources.set(element, source); }
      }
      const gain = context.createGain();
      source.connect(gain); gain.connect(mix);
      const update = () => { gain.gain.value = element.paused || element.muted ? 0 : element.volume; };
      element.addEventListener('volumechange', update);
      element.addEventListener('play', update);
      element.addEventListener('pause', update);
      const onEmptied = () => detach(element);
      element.addEventListener('emptied', onEmptied, {once: true});
      hooked.set(element, {source, gain, update, onEmptied});
      update();
      context.resume().catch(() => {});
    } catch (_) { /* Already owned by the page or origin policy: preserve playback. */ }
  }
  const scan = () => {
    document.querySelectorAll('audio,video').forEach(attach);
    for (const element of hooked.keys()) if (!element.isConnected && !detachedPlayers.has(element)) detach(element);
  };
  const observer = new MutationObserver(scan);
  const observe = () => { if (document.documentElement) { observer.observe(document.documentElement, {childList: true, subtree: true}); scan(); } };
  if (document.documentElement) observe(); else document.addEventListener('DOMContentLoaded', observe, {once: true});
  const NativeAudio = window.Audio;
  if (NativeAudio) window.Audio = new Proxy(NativeAudio, {construct(Target, args, NewTarget) {
    const element = Reflect.construct(Target, args, NewTarget); detachedPlayers.add(element);
    element.addEventListener('playing', () => attach(element)); return element;
  }});
  document.addEventListener('playing', event => attach(event.target), true);
  window.__obsAudioCapture = {context, connect: node => node.connect(mix)};
  window.addEventListener('pagehide', () => { observer.disconnect(); context.close(); }, {once: true});
  scan();
})();
