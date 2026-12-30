/**
 * Measures what the reader is showing, for auto page turn (自动翻页): how much text one screen
 * holds, how many pictures it carries, where the continuous chapter ends and where each line of
 * text sits. Only counts and viewport-relative geometry leave the page — never book text.
 *
 * Shared by every host (Android / Apple / Windows) so the reading speed means the same thing
 * everywhere; `reader/src/main.ts` exposes it as `window.yy.autoScreen(columns)`.
 */

/** [left, right, bottom] of one line, as fractions of the viewport. */
export type ScreenLine = [number, number, number];

export interface ScreenSample {
  /** Reading units on screen: one per Chinese character or digit, two per English word. */
  units: number;
  /** Visible inline pictures, each of which adds a few seconds to the page. */
  images: number;
  /** The continuous chapter's bottom edge, as a fraction of the viewport height. */
  bottom: number;
  lines: ScreenLine[];
}

/**
 * @param columns 1 or 2: which column a line sits in, so a two-column page's lines are read
 *   left column first.
 */
export function measureScreen(columns: number): ScreenSample {
  const root = document.getElementById('yy-content') || document.body;
  const w = window.innerWidth;
  const h = window.innerHeight;
  const range = document.createRange();
  const chapter = document.getElementById('yy-continuous-chapter');
  const rows: { l: number; r: number; y: number; col: number }[] = [];
  const visible = (r: DOMRect): boolean =>
    r.width > 0 && r.height > 0 && r.right > 0 && r.left < w && r.bottom > 0 && r.top < h;
  function line(r: DOMRect): void {
    const left = Math.max(0, r.left);
    const right = Math.min(w, r.right);
    const col = columns === 2 && (left + right) / 2 >= w / 2 ? 1 : 0;
    const previous = rows[rows.length - 1];
    // One line of a paragraph may arrive as several client rects: glue the ones on the same row.
    if (previous && previous.col === col && Math.abs(previous.y - r.bottom) < r.height * 0.35) {
      previous.l = Math.min(previous.l, left);
      previous.r = Math.max(previous.r, right);
    } else rows.push({ l: left, r: right, y: r.bottom, col });
  }
  // Split only clipped text runs: a long paragraph may straddle two columns or two pages.
  function textIn(node: Text, start: number, end: number): string {
    range.setStart(node, start);
    range.setEnd(node, end);
    const rects = Array.from(range.getClientRects());
    if (!rects.some(visible)) return '';
    if (end - start > 1 && rects.some((r) => !visible(r) || r.top < -1 || r.bottom > h + 1 || r.left < -1 || r.right > w + 1)) {
      const mid = (start + end) >>> 1;
      return textIn(node, start, mid) + textIn(node, mid, end);
    }
    for (const r of rects) if (visible(r)) line(r);
    return node.data.slice(start, end);
  }
  let units = 0;
  let images = 0;
  const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT);
  for (let node = walker.nextNode(); node; node = walker.nextNode()) {
    const text = node as Text;
    if (!text.data.trim()) continue;
    const el = text.parentElement;
    if (!el) continue;
    if (el.closest('style,script,rt,[hidden],[aria-hidden="true"],yy-pages')) continue;
    if (!visible(el.getBoundingClientRect())) continue;
    const css = getComputedStyle(el);
    if (css.visibility !== 'visible' || css.opacity === '0') continue;
    const shown = textIn(text, 0, text.length);
    // An English word reads as two Chinese characters; a number as one.
    const rest = shown.replace(/[A-Za-z]+(?:['’-][A-Za-z]+)*/g, () => {
      units += 2;
      return '';
    });
    units += (rest.match(/\d+|[\p{L}\p{N}]/gu) || []).length;
  }
  const pictures = root.querySelectorAll('img,svg:not(svg svg),video');
  for (const el of Array.from(pictures)) {
    const r = el.getBoundingClientRect();
    if (visible(r) && r.width >= 32 && r.height >= 32 && getComputedStyle(el).visibility === 'visible') images++;
  }
  rows.sort((a, b) => a.col - b.col || a.y - b.y);
  const bottom = chapter
    ? chapter.getBoundingClientRect().bottom
    : document.scrollingElement!.scrollHeight - window.scrollY;
  return { units, images, bottom: bottom / h, lines: rows.map((r) => [r.l / w, r.r / w, Math.min(1, r.y / h)]) };
}
