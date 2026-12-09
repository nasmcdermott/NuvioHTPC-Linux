// The Linux HUD skips textContent writes that would leave a node as it is (controls.js, after the
// linux-host check): WebKitGTK repainted every label on each 250 ms state push. The guard runs here
// against a minimal DOM, to check it skips only true no-ops and never keeps a child the real write
// would have removed. No browser.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');
const source = fs.readFileSync(path.join(__dirname, '../../desktopMain/resources/player-ui/controls.js'), 'utf8');
const block = source.match(/if \(linuxHost && typeof Node === "function"\) \{[\s\S]*?\n\}\n/);

const makeDom = () => {
  class Node {
    constructor(type, data = '') { this.nodeType = type; this.data = data; this.childNodes = []; }
  }
  Object.assign(Node, { ELEMENT_NODE: 1, TEXT_NODE: 3, COMMENT_NODE: 8, DOCUMENT_FRAGMENT_NODE: 11 });
  const writes = [];
  Object.defineProperty(Node.prototype, 'textContent', {
    configurable: true,
    enumerable: true,
    get() {
      return this.nodeType === Node.TEXT_NODE || this.nodeType === Node.COMMENT_NODE
        ? this.data
        : this.childNodes.map(child => child.textContent).join('');
    },
    set(value) {
      writes.push(value);
      const text = value == null ? '' : String(value);
      if (this.nodeType === Node.TEXT_NODE || this.nodeType === Node.COMMENT_NODE) this.data = text;
      else this.childNodes = text === '' ? [] : [new Node(Node.TEXT_NODE, text)];
    },
  });
  const element = (...children) => Object.assign(new Node(Node.ELEMENT_NODE), { childNodes: children });
  const textNode = data => new Node(Node.TEXT_NODE, data);
  return { Node, writes, element, textNode };
};

const install = (linuxHost, dom) => vm.runInNewContext(block[0], { linuxHost, Node: dom.Node, Object, String });

test('the guard is present and Linux-only', () => {
  assert.ok(block, 'guard block found after the linux-host check');
  const dom = makeDom();
  install(false, dom);
  const label = dom.element(dom.textNode('Paused'));
  label.textContent = 'Paused';
  assert.equal(dom.writes.length, 1, 'other hosts keep every write');
});

test('a write that changes nothing is skipped', () => {
  const dom = makeDom();
  install(true, dom);
  const label = dom.element(dom.textNode('12:04'));
  label.textContent = '12:04';
  const empty = dom.element();
  empty.textContent = '';
  empty.textContent = null;
  const text = dom.textNode('x');
  text.textContent = 'x';
  assert.equal(dom.writes.length, 0);
});

test('every other write goes through', () => {
  const dom = makeDom();
  install(true, dom);
  const label = dom.element(dom.textNode('12:04'));
  label.textContent = '12:05';
  assert.equal(label.textContent, '12:05');
  // Same text, but held in a child element: the real write replaces it with a text node.
  const wrapped = dom.element(dom.element(dom.textNode('A')));
  wrapped.textContent = 'A';
  assert.equal(wrapped.childNodes[0].nodeType, dom.Node.TEXT_NODE);
  // Two text nodes that read as the same string are still replaced by one.
  const split = dom.element(dom.textNode('A'), dom.textNode('B'));
  split.textContent = 'AB';
  assert.equal(split.childNodes.length, 1);
  const cleared = dom.element(dom.textNode('x'));
  cleared.textContent = '';
  assert.equal(cleared.childNodes.length, 0);
  assert.equal(dom.writes.length, 4);
});
