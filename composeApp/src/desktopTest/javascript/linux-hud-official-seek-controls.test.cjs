// Static checks on controls.css: the Official layout's centre controls keep the rewind/fast-forward
// buttons (they are the only transport that steps on a live channel — the cache-clamped live seeks)
// while upstream's no-previous-episode rule stays. Guards the change that made them visible there;
// it does not prove the layout on screen.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const css = fs.readFileSync(
  path.join(__dirname, '../../desktopMain/resources/player-ui/controls.css'), 'utf8');
const js = fs.readFileSync(
  path.join(__dirname, '../../desktopMain/resources/player-ui/controls.js'), 'utf8');
const html = fs.readFileSync(
  path.join(__dirname, '../../desktopMain/resources/player-ui/controls.html'), 'utf8');

const strippedCss = () => css.replace(/\/\*[\s\S]*?\*\//g, '');

// Bodies of every rule whose selector text contains `selector`, comments stripped.
function ruleBodies(selector) {
  const stripped = strippedCss();
  const bodies = [];
  let index = 0;
  for (;;) {
    index = stripped.indexOf(selector, index);
    if (index < 0) break;
    const open = stripped.indexOf('{', index);
    const close = stripped.indexOf('}', open);
    if (open < 0 || close < 0) break;
    bodies.push(stripped.slice(open + 1, close));
    index = close + 1;
  }
  return bodies;
}

test('the Official layout shows the rewind and fast-forward buttons', () => {
  // No rule may hide the seek controls under .official-hud: reverting the visibility change would
  // read exactly like this assertion's failure.
  const hideRules = strippedCss().match(
    /[^{}]*official-hud[^{}]*\{[^}]*display:\s*none[^}]*\}/g) || [];
  assert.ok(hideRules.length >= 1, 'the official-hud hiding rules exist');
  for (const rule of hideRules) {
    assert.doesNotMatch(rule, /seek-control|data-command="seek(Back|Forward)"/,
      'an official-hud rule hides the seek controls: ' + rule.trim());
  }
});

test('the Official layout still hides upstream\'s previous-episode button', () => {
  const hidden = ruleBodies('.player.official-hud .center-controls [data-command="previousEpisode"]');
  assert.ok(hidden.length >= 1, 'the previous-episode hiding rule exists');
  for (const body of hidden) assert.match(body, /display:\s*none/);
});

test('the visible Official seek buttons are sized as the official 48px circles', () => {
  const sized = ruleBodies('.player.official-hud .side-control');
  assert.ok(sized.some((body) => /width:\s*calc\(var\(--user-scale\) \* 48px\)/.test(body)),
    'the official side-control sizing covers .side-control.seek-control');
});

test('the Official seek buttons join the pad/keyboard nav through the real candidate scan', () => {
  // Bar nav gathers .side-control[data-command] with .action and .header-button; the seek buttons
  // carry data-command="seekBack"/"seekForward", so visibility is all they needed.
  assert.match(js, /querySelectorAll\("\.action\[data-command\], \.side-control\[data-command\]/);
  assert.match(html, /class="side-control seek-control" data-command="seekBack"/);
  assert.match(html, /class="side-control seek-control" data-command="seekForward"/);
});
