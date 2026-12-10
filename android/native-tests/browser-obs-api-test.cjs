// SPDX-License-Identifier: GPL-2.0-or-later
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const source = fs.readFileSync(require('node:path').join(__dirname, '../app/src/main/assets/browser-obs-api.js'), 'utf8');
const sent = [], events = [];
let timer, pagehide;
const window = {ObsBrowserHost: {postMessage: text => sent.push(JSON.parse(text))},
  dispatchEvent: event => events.push(event), addEventListener: (_, fn) => { pagehide = fn; }};
window.top = window;
const context = vm.createContext({window, Map, Object, JSON, CustomEvent: class {constructor(type, options) { this.type = type; this.detail = options.detail; }},
  setTimeout: () => 1, clearTimeout() {}, setInterval: fn => { timer = fn; return 1; }, clearInterval() {}});
vm.runInContext(source, context); vm.runInContext(source, context);
let scene;
window.obsstudio.getControlLevel(value => assert.equal(value, 2));
assert.equal(window.obsstudio.startStreaming, undefined, 'READ_USER must not expose broadcast controls');
window.obsstudio.getCurrentScene(value => { scene = value; });
function respond(data) { const request = sent.shift(); window.ObsBrowserHost.onmessage({data: JSON.stringify({id: request.id, data})}); }
const first = {scene: {name: 'A', width: 1920, height: 1080}, scenes: ['A', 'B'], status: {streaming: false, recording: false}};
respond(first); assert.equal(scene.name, 'A');
timer(); respond(first);
timer(); respond({...first, scene: {...first.scene, name: 'B'}, status: {streaming: true, recording: false}});
assert.equal(events.filter(event => event.type === 'obsSceneChanged').length, 1);
assert.equal(events.filter(event => event.type === 'obsStreamingStarted').length, 1);
window.__obsSourceState(false); timer(); assert.equal(sent.length, 0, 'Inactive sources must stop polling');
assert.equal(events.at(-1).detail.active, false);
pagehide();
console.log('BROWSER_OBS_API_PASS read permissions, callbacks, events, reinjection and inactive lifecycle');
