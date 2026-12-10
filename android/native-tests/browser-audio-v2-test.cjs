// SPDX-License-Identifier: GPL-2.0-or-later
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname, '../app/src/main/assets/browser-audio.js'), 'utf8');
const contexts = [], elements = [];
class AudioNode {
  constructor(context) { this.context = context; this.connections = []; this.gain = {value: 1}; }
  connect(target) { this.connections.push(target); return target; }
  disconnect(target) { this.connections = target ? this.connections.filter(value => value !== target) : []; }
}
class AudioContext {
  constructor() { contexts.push(this); this.destination = new AudioNode(this); this.sampleRate = 48000; }
  createGain() { return new AudioNode(this); }
  createScriptProcessor() { return new AudioNode(this); }
  createMediaStreamDestination() { const node = new AudioNode(this); node.stream = {}; return node; }
  createMediaStreamSource() { return new AudioNode(this); }
  createMediaElementSource(element) { element.source = new AudioNode(this); return element.source; }
  resume() { return Promise.resolve(); } close() {}
}
class Audio {
  constructor(src) { this.src = this.currentSrc = src; this.paused = false; this.muted = false; this.volume = 1; this.isConnected = false; this.events = {}; elements.push(this); }
  addEventListener(name, callback) { this.events[name] = callback; }
  removeEventListener(name) { delete this.events[name]; }
}
const window = {AudioContext, AudioNode, Audio, ObsPageAudio: {pcm() {}}, addEventListener() {}};
vm.runInNewContext(source, {window, URL, location: new URL('https://test.invalid'), btoa() {},
  document: {documentElement: null, querySelectorAll: () => [], addEventListener() {}},
  MutationObserver: class {observe() {} disconnect() {}}});
const pageContext = new window.AudioContext(), node = pageContext.createGain();
const returned = node.connect(pageContext.destination);
assert.equal(returned, pageContext.destination, 'connect must retain its return contract');
assert.notEqual(node.connections[0], pageContext.destination, 'Page audio must not leak to the speaker');
node.disconnect(pageContext.destination); assert.equal(node.connections.length, 0);
const detached = new window.Audio('https://test.invalid/tone.wav'); detached.events.playing();
assert.ok(detached.source, 'new Audio() outside the DOM must be captured');
assert.ok(!detached.source.connections.includes(contexts[0].destination), 'Captured media must remain silent locally');
console.log('BROWSER_AUDIO_V2_PASS document-start, detached Audio, Web Audio routing and disconnect semantics');
