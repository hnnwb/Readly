// Diagnostic sampler for the epub-test build: records what the document reports on every animation
// frame while a page turn is captured, so a size change that flashes by can be read back later.
// Native calls `window.__yyDiagStart()` / `window.__yyDiagStop()`; these are not part of the
// window.yy contract.

interface DiagFrame {
  t: number;
  px: number;
  py: number;
  vw: number;
  vh: number;
  dpr: number;
  vs: number | null;
  root: number;
  body: number;
  probe: number;
  gen: number;
  sizes: Record<string, number>;
  ready: boolean;
  mode: string | null;
  orig: boolean;
  sw: number;
  sh: number;
  fonts: string | null;
  htmlStyle: string;
  bodyStyle: string;
  /** Rendered glyph box of the hidden 16px probe (reflects text autosizing / transforms). */
  probeW: number;
  probeH: number;
  /** Rendered box of the first text-bearing block: catches transforms or zoom on content. */
  blockW: number;
  blockH: number;
  blockTop: number;
  /** Number of mutations recorded so far (details in `mutations`). */
  mut: number;
}

interface DiagMutation {
  t: number;
  kind: string;
  target: string;
  attr?: string;
  old?: string;
  now?: string;
  added?: string;
  removed?: string;
}

// Native rolls long turns over to a new segment, including the post-landing tail.
const MAX_FRAMES = 300;
const MAX_MS = 6000;
const MAX_MUTATIONS = 200;

let frames: DiagFrame[] = [];
let mutations: DiagMutation[] = [];
let running = false;
let raf = 0;
let startedAt = 0;
let probe: HTMLElement | null = null;
let observer: MutationObserver | null = null;
let generationOf: () => number = () => 0;

function round(value: number): number {
  return Math.round(value * 100) / 100;
}

function px(value: string): number {
  const n = parseFloat(value);
  return isFinite(n) ? round(n) : 0;
}

/** A hidden 16px span: its computed size divided by 16 is WebView's text zoom factor. */
function probeSize(): number {
  if (!probe || !probe.isConnected) {
    probe = document.createElement('span');
    probe.setAttribute('aria-hidden', 'true');
    probe.textContent = '测Ag';
    probe.style.cssText = 'position:absolute;left:-9999px;top:0;visibility:hidden;pointer-events:none;' +
      'font-size:16px;line-height:normal;white-space:nowrap';
    (document.body ?? document.documentElement).appendChild(probe);
  }
  return px(getComputedStyle(probe).fontSize);
}

/** Rendered box of the probe's text node: changes when used glyph size changes, even if computed style does not. */
function probeRect(): { w: number; h: number } {
  if (!probe || !probe.isConnected || !probe.firstChild) return { w: 0, h: 0 };
  const range = document.createRange();
  range.selectNodeContents(probe);
  const r = range.getBoundingClientRect();
  return { w: round(r.width), h: round(r.height) };
}

/** Rendered box of the first text-bearing block in the content column. */
function blockRect(): { w: number; h: number; top: number } {
  const list = document.documentElement.querySelectorAll<HTMLElement>(
    '#yy-content p, #yy-content div, #yy-content h1, #yy-content h2, #yy-content h3, #yy-content blockquote, #yy-content li',
  );
  for (let i = 0; i < list.length && i < 40; i++) {
    const el = list[i];
    if (!el.textContent || !el.textContent.trim()) continue;
    const r = el.getBoundingClientRect();
    return { w: round(r.width), h: round(r.height), top: round(r.top) };
  }
  return { w: 0, h: 0, top: 0 };
}

function describe(el: Element | null): string {
  if (!el) return '?';
  const id = el.id ? '#' + el.id : '';
  const cls = typeof el.className === 'string' && el.className.trim()
    ? '.' + el.className.trim().split(/\s+/).slice(0, 3).join('.')
    : '';
  return el.tagName.toLowerCase() + id + cls;
}

function recordMutation(m: MutationRecord): void {
  if (mutations.length >= MAX_MUTATIONS) return;
  const t = Math.round(performance.now() - startedAt);
  if (m.type === 'attributes') {
    const el = m.target as Element;
    mutations.push({
      t,
      kind: 'attr',
      target: describe(el),
      attr: m.attributeName || '',
      old: (m.oldValue || '').slice(0, 160),
      now: (el.getAttribute(m.attributeName || '') || '').slice(0, 160),
    });
    return;
  }
  const added = Array.from(m.addedNodes).map((n) => describe(n as Element)).join(',');
  const removed = Array.from(m.removedNodes).map((n) => describe(n as Element)).join(',');
  mutations.push({ t, kind: 'child', target: describe(m.target as Element), added, removed });
}

function startObserver(): void {
  if (observer) return;
  const target = document.documentElement;
  if (!target) return;
  observer = new MutationObserver((list) => {
    for (const m of list) recordMutation(m);
  });
  observer.observe(target, {
    attributes: true,
    attributeOldValue: true,
    attributeFilter: ['style', 'class'],
    childList: true,
    subtree: true,
  });
}

function stopObserver(): void {
  if (!observer) return;
  observer.disconnect();
  observer = null;
}

/** How many text-bearing blocks currently render at each computed font size. */
function sizesOf(): Record<string, number> {
  const out: Record<string, number> = {};
  const list = document.documentElement.querySelectorAll<HTMLElement>(
    '#yy-content p, #yy-content div, #yy-content h1, #yy-content h2, #yy-content h3, #yy-content h4, ' +
      '#yy-content h5, #yy-content h6, #yy-content blockquote, #yy-content li',
  );
  const limit = Math.min(list.length, 160);
  for (let i = 0; i < limit; i++) {
    const el = list[i];
    if (!el.textContent || !el.textContent.trim()) continue;
    const key = String(px(getComputedStyle(el).fontSize));
    out[key] = (out[key] || 0) + 1;
  }
  return out;
}

function sample(): void {
  const root = document.documentElement;
  const body = document.body;
  const se = document.scrollingElement || root;
  const vv = window.visualViewport;
  const fonts = (document as unknown as { fonts?: { status?: string } }).fonts;
  const pr = probeRect();
  const br = blockRect();
  frames.push({
    t: Math.round(performance.now() - startedAt),
    px: round(window.pageXOffset),
    py: round(window.pageYOffset),
    vw: window.innerWidth,
    vh: window.innerHeight,
    dpr: window.devicePixelRatio,
    vs: vv ? Math.round(vv.scale * 1000) / 1000 : null,
    root: px(getComputedStyle(root).fontSize),
    body: body ? px(getComputedStyle(body).fontSize) : 0,
    probe: probeSize(),
    gen: generationOf(),
    sizes: sizesOf(),
    ready: root.hasAttribute('data-yy-ready'),
    mode: root.getAttribute('data-yy-mode'),
    orig: root.hasAttribute('data-yy-original-layout'),
    sw: se.scrollWidth,
    sh: se.scrollHeight,
    fonts: fonts && fonts.status ? fonts.status : null,
    htmlStyle: (root.getAttribute('style') || '').slice(0, 300),
    bodyStyle: body ? (body.getAttribute('style') || '').slice(0, 200) : '',
    probeW: pr.w,
    probeH: pr.h,
    blockW: br.w,
    blockH: br.h,
    blockTop: br.top,
    mut: mutations.length,
  });
}

export function installDiag(generation: () => number): void {
  generationOf = generation;
  const w = window as unknown as { __yyDiagStart?: () => void; __yyDiagStop?: () => string };
  w.__yyDiagStart = (): void => {
    frames = [];
    mutations = [];
    startedAt = performance.now();
    startObserver();
    if (running) return;
    running = true;
    const tick = (): void => {
      if (!running) return;
      sample();
      if (frames.length > MAX_FRAMES) frames.shift();
      if (performance.now() - startedAt >= MAX_MS) {
        running = false;
        stopObserver();
        return;
      }
      raf = requestAnimationFrame(tick);
    };
    raf = requestAnimationFrame(tick);
  };
  w.__yyDiagStop = (): string => {
    running = false;
    if (raf) cancelAnimationFrame(raf);
    raf = 0;
    stopObserver();
    return JSON.stringify({ frames, mutations, stoppedAt: Math.round(performance.now() - startedAt) });
  };
}
