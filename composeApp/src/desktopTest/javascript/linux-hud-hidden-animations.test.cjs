// Layers that hide by fading to opacity 0 stay in the page, so an endless animation inside one keeps
// WebKitGTK (CPU-painted on Linux) repainting behind the video. Each must pause while its layer is
// hidden. No browser.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');
const ui = path.join(__dirname, '../../desktopMain/resources/player-ui');
const css = fs.readFileSync(path.join(ui, 'controls.css'), 'utf8').replace(/\/\*[\s\S]*?\*\//g, '');

const rules = [...css.matchAll(/([^{}]+)\{([^{}]*)\}/g)].map(([, selector, body]) => ({
  selectors: selector.split(',').map(s => s.trim()).filter(Boolean),
  body,
}));

const pausedSelectors = rules
  .filter(rule => /animation-play-state:\s*paused\s*!important/.test(rule.body))
  .flatMap(rule => rule.selectors);

// The layers that fade out with opacity, by the class that shows them.
const fadingLayers = ['.center-status', '.opening-overlay', '.next-episode-card', '.skip-submit-toast'];

test('the two spinners pause while hidden', () => {
  assert.ok(pausedSelectors.includes('.center-status:not(.visible) .center-spinner'));
  assert.ok(pausedSelectors.includes('.opening-overlay:not(.visible) .opening-spinner'));
});

test('every endless animation in a fading layer pauses while that layer is hidden', () => {
  // The element an animated selector targets, e.g. ".opening-artwork" or "::before" of the layer.
  const target = selector => {
    const last = selector.split(/\s+/).pop();
    return last.replace(/\.(visible|image-loaded|image-loading|searching|phase-capturing|has-artwork|iptv-loading)\b/g, '')
      .replace(/:not\([^)]*\)/g, '');
  };
  const missing = [];
  for (const rule of rules) {
    if (!/animation:[^;]*\binfinite\b/.test(rule.body)) continue;
    for (const selector of rule.selectors) {
      const layer = fadingLayers.find(name => selector.includes(name));
      const element = target(selector);
      const own = element.startsWith('.opening-') || element.startsWith('.center-') ||
        element.startsWith('.next-episode-') || element.startsWith('.skip-submit-toast');
      if (!layer && !own) continue;
      const covered = pausedSelectors.some(paused => paused.includes(':not(.visible)') && target(paused) === element);
      if (!covered) missing.push(selector);
    }
  }
  assert.deepEqual(missing, []);
});
