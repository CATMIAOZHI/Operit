const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { test } = require('node:test');

const kotlin = fs.readFileSync(path.resolve(__dirname, '../../app/src/main/java/com/ai/assistance/operit/core/tools/defaultTool/standard/StandardWebVisitTool.kt'), 'utf8');
const quietMs = Number(kotlin.match(/const val DOM_QUIET_MS = (\d+)L/)[1]);
const probe = kotlin.match(/val SETTLE_PROBE_SCRIPT\s*=\s*"""([\s\S]*?)"""/)[1].replaceAll('$DOM_QUIET_MS', quietMs);

function style() {
  return {
    display: '', visibility: '', contentVisibility: '',
    set cssText(css) {
      const rules = Object.fromEntries(css.trim().split(';').filter(Boolean).map(rule => rule.split(':').map(s => s.trim())));
      this.display = rules.display || '';
      this.visibility = rules.visibility || '';
      this.contentVisibility = rules['content-visibility'] || '';
    }
  };
}

function fixture(middleCount = 0, landmark = null, trailingParagraphs = 0) {
  let now = 0, observer, options, ranges = 0, sampledChars = 0;
  const attrs = new Map();
  const target = { style: style(), getAttribute: n => attrs.get(n) ?? null, hasAttribute: n => attrs.has(n) };
  function paragraph(text, shown = () => true) {
    const el = { nodeType: 1, localName: 'p', shown };
    el.childNodes = [{
      nodeType: 3, parentElement: el, length: text.length,
      substringData(start, count) {
        assert.ok(count <= 48);
        sampledChars += count;
        return text.slice(start, start + count);
      }
    }];
    return el;
  }
  const hasClass = name => (attrs.get('class') || '').split(' ').includes(name);
  const body = {
    nodeType: 1, localName: 'body',
    get innerText() { throw Error('observer polling must not read the complete body'); },
    childNodes: [
      paragraph('already readable '.repeat(10_000)),
      ...Array.from({ length: middleCount }, () => paragraph('middle paragraph')),
      paragraph('First stage', () => hasClass('stage-one')),
      paragraph('Other stage', () => hasClass('stage-two')),
      ...Array.from({ length: trailingParagraphs }, () => paragraph('trailing paragraph'))
    ]
  };
  if (landmark) {
    const wrapper = (localName, childNodes) => ({ nodeType: 1, localName, childNodes });
    const chrome = tag => wrapper(tag, Array.from({ length: 1_000 }, () => paragraph(' ')));
    const article = wrapper(landmark, body.childNodes);
    body.childNodes = [chrome('nav'), article, chrome('footer')];
  }
  function indexElements(el) {
    const descendants = [];
    for (const child of el.childNodes ?? []) {
      if (child.nodeType === 1) descendants.push(child, ...indexElements(child));
    }
    el.getElementsByTagName = () => descendants;
    el.querySelector = selector => descendants.find(child =>
      child.localName === (selector.startsWith('main') ? 'main' : 'article')) ?? null;
    return descendants;
  }
  indexElements(body);
  const page = {
    window: {}, Date: { now: () => now },
    MutationObserver: class { constructor(f) { observer = f; } observe(_, o) { options = o; } },
    PerformanceObserver: class { observe() {} }, getComputedStyle: el => el.style || { visibility: 'visible' },
    document: {
      readyState: 'complete', body, createElement: () => ({ style: style() }),
      createRange() {
        ranges++;
        let node;
        return { setStart(n) { node = n; }, setEnd() {},
          getBoundingClientRect: () => ({ width: node.parentElement.shown() ? 100 : 0 }) };
      }
    }
  };
  function poll(t) { now = t; return JSON.parse(vm.runInNewContext(probe, page)); }
  function change(t, name, value) {
    now = t;
    const oldValue = target.getAttribute(name);
    if (value === null) attrs.delete(name); else attrs.set(name, value);
    if (name === 'style') target.style.cssText = value || '';
    if (options.attributeFilter.includes(name)) {
      assert.equal(options.attributeOldValue, true);
      observer([{ type: 'attributes', target, attributeName: name, oldValue }]);
    }
  }
  poll(0);
  assert.equal(poll(quietMs).t, 50);
  return { poll, change, samples: () => ranges, sampledChars: () => sampledChars };
}

test('each stage of a disclosure restarts the quiet period on an already readable page', () => {
  for (const [name, closed, open] of [
    ['hidden', '', null], ['open', null, ''], ['aria-hidden', 'true', 'false'], ['aria-expanded', 'false', 'true'],
    ['style', 'display:none', 'display:block'], ['style', 'visibility:hidden', 'visibility:visible'],
    ['style', 'content-visibility:hidden', 'content-visibility:auto']
  ]) {
    const f = fixture();
    f.change(500, name, closed);
    f.change(700, name, open);
    assert.equal(f.poll(750).m, 50, name);
    assert.equal(f.poll(750).t, -1, name);
    assert.equal(f.poll(700 + quietMs).t, 50, name);
  }
});

test('decorative updates and repeated boolean attributes leave the quiet period intact', () => {
  const f = fixture();
  f.change(500, 'open', '');
  for (let t = 550; t <= 1500; t += 50) {
    f.change(t, 'open', 'open');
    f.change(t, 'class', `pulse-${t}`);
    f.change(t, 'data-frame', String(t));
    f.change(t, 'style', `display:block; transform:translateX(${t}px)`);
  }
  assert.equal(f.poll(1500).m, 1000);
  assert.equal(f.poll(1500).t, 50);
});

test('class-driven reveals and same-length swaps restart quiet time beyond a long readable lead', () => {
  const f = fixture(2_000);
  f.change(500, 'class', 'stage-one');
  assert.equal(f.poll(550).m, 50);
  assert.equal(f.poll(550).t, -1);
  assert.equal(f.poll(800).t, 50);
  f.change(900, 'class', 'stage-two');
  assert.equal(f.poll(950).m, 50);
  for (let i = 0; i < 30; i++) f.change(960 + i, 'class', `stage-two pulse-${i}`);
  const samplesBefore = f.samples(), charsBefore = f.sampledChars();
  assert.equal(f.poll(1200).m, 300);
  assert.equal(f.poll(1200).t, 50);
  assert.equal(f.samples() - samplesBefore, 1);
  assert.ok(f.sampledChars() - charsBefore <= 128 * 96);
  f.change(1300, 'class', '');
  assert.equal(f.poll(1350).m, 50);
});

test('a readable middle section settles and reopens between a long navigation and footer', () => {
  for (const landmark of ['main', 'article', 'section']) {
    // The chrome has 2,000 text nodes but no readable text. Only the middle section
    // can satisfy the fixture's initial readability assertion.
    const f = fixture(2_000, landmark);
    const charsBefore = f.sampledChars(), samplesBefore = f.samples();
    f.change(500, 'class', 'stage-one');
    assert.equal(f.poll(550).m, 50, landmark);
    assert.equal(f.poll(800).t, 50, landmark);
    assert.equal(f.samples() - samplesBefore, 1);
    assert.ok(f.sampledChars() - charsBefore <= 128 * 96);
    f.change(900, 'class', 'stage-two');
    assert.equal(f.poll(950).m, 50, landmark);
    f.change(1000, 'class', 'stage-two animated');
    assert.equal(f.poll(1200).m, 300, landmark);
  }
});

test('uniform samples see a class reveal far from both edges of the article itself', () => {
  const f = fixture(1_000, 'article', 999);
  f.change(500, 'class', 'stage-one');
  assert.equal(f.poll(550).m, 50);
  assert.equal(f.poll(800).t, 50);
  f.change(900, 'class', '');
  assert.equal(f.poll(950).m, 50);
});
