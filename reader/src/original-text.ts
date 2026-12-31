// Original-layout typography: publishers often shrink front matter (colophons, blurbs, cast
// lists) well below the book's base size (e.g. 0.55em ≈ 9px). Flipping between those sections
// and ordinary chapters then makes the text jump in size. Raise undersized text blocks back to
// the book's body size; blocks that already hold larger publisher-sized text keep their scale,
// and raised text stays on the publisher's page count (framed cards shrink their frame instead
// of splitting across pages).

const skippedBlocks = 'script, style, svg, math, .yy-meta, .yy-ch-summary, rt, rp, sup, sub, small';

/** Smallest text share of the book's root size. 1em keeps front matter at the same size as
 *  ordinary chapters so a page turn never changes the text size. */
const minimumTextScale = 1;

let zoomProbe: HTMLElement | null = null;

/** Blocks whose font size this module raised, kept across measures so framed cards stay fitted. */
const raisedBlocks = new Set<HTMLElement>();

/** Android WebView's font size setting (text zoom) multiplies every computed font size. A 16px
 *  probe measures the factor so the floor is written back as CSS pixels and zoomed only once. */
function textZoomFactor(): number {
  if (!zoomProbe || !zoomProbe.isConnected) {
    zoomProbe = document.createElement('span');
    zoomProbe.setAttribute('aria-hidden', 'true');
    zoomProbe.style.cssText = 'position:absolute;left:-9999px;top:0;width:0;height:0;overflow:hidden;' +
      'visibility:hidden;pointer-events:none;font-size:16px;line-height:0';
    (document.body ?? document.documentElement).appendChild(zoomProbe);
  }
  const probe = parseFloat(getComputedStyle(zoomProbe).fontSize);
  return probe > 0 && isFinite(probe) ? probe / 16 : 1;
}

interface TextFloor {
  /** Floor in CSS pixels to write on a block (before WebView text zoom is applied). */
  px: number;
  /** Floor as computed style reports it (after WebView text zoom is applied). */
  computed: number;
}

function originalTextFloor(): TextFloor {
  const root = parseFloat(getComputedStyle(document.documentElement).fontSize);
  const zoom = textZoomFactor();
  const specified = Math.max(16, isFinite(root) ? root / zoom : 16) * minimumTextScale;
  return { px: specified, computed: specified * zoom };
}

function isBlock(style: CSSStyleDeclaration): boolean {
  return !style.display.startsWith('inline') && style.display !== 'contents' && style.display !== 'none';
}

/** The frame (with its bottom margin, which WebKit counts inside a column) stays on one page. */
function frameFits(frame: HTMLElement): boolean {
  if (frame.getClientRects().length > 1) return false;
  const style = getComputedStyle(frame);
  const bottom = frame.getBoundingClientRect().bottom + (parseFloat(style.marginBottom) || 0);
  const body = document.body;
  const limit = body.getBoundingClientRect().bottom - parseFloat(getComputedStyle(body).paddingBottom);
  return bottom <= limit + 1;
}

/** A framed publisher box (border-image frame) whose content was raised can no longer fit one
 *  page. Narrowing the frame widens the text box, so the card stays whole instead of splitting. */
function fitRaisedFrame(frame: HTMLElement): void {
  if (frameFits(frame)) return;
  const border = parseFloat(getComputedStyle(frame).borderTopWidth);
  if (!(border > 8)) return;
  const saved = frame.style.getPropertyValue('border-width');
  const savedPriority = frame.style.getPropertyPriority('border-width');
  for (let next = Math.floor(border / 2); next >= 8; next = Math.floor(next / 2)) {
    frame.style.setProperty('border-width', next + 'px', 'important');
    if (frameFits(frame)) return;
  }
  if (saved) frame.style.setProperty('border-width', saved, savedPriority);
  else frame.style.removeProperty('border-width');
}

/** Re-check every measure (after the publisher media is marked): web fonts and illustration
 *  styling landing later can change how many lines a card takes. */
export function fitOriginalTextFrames(section: HTMLElement): void {
  const html = document.documentElement;
  if (!html.hasAttribute('data-yy-original-layout')) return;
  if (html.getAttribute('data-yy-mode') !== 'paginated' || html.getAttribute('data-yy-writing') === 'vertical') return;
  const frames = new Set<HTMLElement>();
  for (const element of raisedBlocks) {
    if (!element.isConnected) {
      raisedBlocks.delete(element);
      continue;
    }
    if (!section.contains(element)) continue;
    for (let node: HTMLElement | null = element; node; node = node.parentElement) {
      if (getComputedStyle(node).borderImageSource !== 'none') frames.add(node);
      if (node === section) break;
    }
  }
  frames.forEach(fitRaisedFrame);
}

export function normalizeOriginalFontSizes(section: HTMLElement): void {
  if (!document.documentElement.hasAttribute('data-yy-original-layout')) return;
  const floor = originalTextFloor();
  for (const element of [section, ...Array.from(section.querySelectorAll<HTMLElement>('*'))]) {
    if (!(element instanceof HTMLElement) || element.closest(skippedBlocks)) continue;
    if (!element.textContent?.trim()) continue;
    const style = getComputedStyle(element);
    if (!isBlock(style) || parseFloat(style.fontSize) >= floor.computed - 0.01) continue;
    // Resizing a block rescales its em/% children; leave blocks that already contain
    // publisher-sized larger text (e.g. a chapter heading with a big <b> name) untouched.
    let holdsLarger = false;
    for (const child of Array.from(element.querySelectorAll<HTMLElement>('*'))) {
      if (child.closest(skippedBlocks)) continue;
      if (parseFloat(getComputedStyle(child).fontSize) >= floor.computed - 0.01) {
        holdsLarger = true;
        break;
      }
    }
    if (!holdsLarger) {
      element.style.setProperty('font-size', floor.px + 'px');
      raisedBlocks.add(element);
    }
  }
}
