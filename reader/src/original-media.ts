// Reflowable book layout: let standalone illustrations fit the column while keeping inline art in its text.
const mediaSelector = 'img, svg, video, canvas, object';
const artworkAttr = 'data-yy-illustration';
const wrapperAttr = 'data-yy-media-wrapper';
const bleedAttr = 'data-yy-media-bleed';
const footnoteSelector = 'sup, .yy-noteref, .yy-footnote, [role="doc-noteref"], [epub\\:type~="noteref"], ' +
  'a[href*="footnote" i], img[class*="footnote" i]';

export function clearOriginalMedia(section: HTMLElement): void {
  for (const element of section.querySelectorAll('[' + artworkAttr + '], [' + wrapperAttr + '], [' + bleedAttr + ']')) {
    element.removeAttribute(artworkAttr);
    element.removeAttribute(wrapperAttr);
    element.removeAttribute(bleedAttr);
  }
}

const isFullWidth = (width: string | null): boolean => width === '100%' || width === '100vw';

/** Stylesheet fallback for WebViews without CSS Typed OM. The measured width must agree as well. */
type MediaStyleRule = [selector: string, width: string, display: string];

function* fullWidthRules(rules: CSSRuleList): IterableIterator<MediaStyleRule> {
  for (const rule of rules) {
    if (rule instanceof CSSStyleRule) {
      if (isFullWidth(rule.style.width) || rule.style.display.startsWith('inline')) {
        yield [rule.selectorText, rule.style.width, rule.style.display];
      }
    }
    if (rule instanceof CSSMediaRule && !matchMedia(rule.conditionText).matches) continue;
    if (rule instanceof CSSSupportsRule && !CSS.supports(rule.conditionText)) continue;
    if (rule instanceof CSSImportRule && rule.styleSheet && (!rule.media.mediaText || matchMedia(rule.media.mediaText).matches)) {
      try {
        yield* fullWidthRules(rule.styleSheet.cssRules);
      } catch {
        // Cross-origin imports are inaccessible through CSSOM.
      }
    }
    if ('cssRules' in rule) yield* fullWidthRules((rule as CSSGroupingRule).cssRules);
  }
}

function declaredFullWidth(element: Element, fallback: () => MediaStyleRule[]): boolean {
  const typed = (element as Element & { computedStyleMap?: () => { get(name: string): { toString(): string } | undefined } })
    .computedStyleMap?.().get('width')?.toString();
  if (typed === 'auto' || typed?.endsWith('%')) return isFullWidth(typed);
  const inline = (element as HTMLElement).style?.width;
  if (inline && (!typed || inline !== '100%')) return isFullWidth(inline);
  if (!typed && isFullWidth(element.getAttribute('width'))) return true;
  const parent = element.parentElement;
  // Typed OM resolves vw to px but retains percentages. Avoid treating a fixed pixel
  // width as a winning percentage declaration when Typed OM is available.
  if (!parent || !fallback().some(([selector, width]) =>
    (!typed || width === '100vw') && isFullWidth(width) && element.matches(selector))) return false;
  const style = getComputedStyle(parent);
  const parentWidth = parent.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
  const width = parseFloat(getComputedStyle(element).width);
  return Math.abs(width - parentWidth) <= 1 || Math.abs(width - window.innerWidth) <= 1;
}

function firstVisualNode(section: HTMLElement): Node | null {
  const walker = document.createTreeWalker(section, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT, {
    acceptNode(node) {
      if (node instanceof Element) {
        if (node.matches('script, style, template, [hidden], .yy-meta, .yy-ch-summary') ||
            getComputedStyle(node).display === 'none') return NodeFilter.FILTER_REJECT;
        return node.matches(mediaSelector) ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP;
      }
      return node.textContent?.trim() ? NodeFilter.FILTER_ACCEPT : NodeFilter.FILTER_SKIP;
    },
  });
  return walker.nextNode();
}

function explicitlyInline(element: Element, rules: () => MediaStyleRule[]): boolean {
  const style = (element as HTMLElement).style;
  if (style?.display.startsWith('inline')) return true;
  return rules().some(([selector, , display]) => display.startsWith('inline') && element.matches(selector));
}

export function markOriginalIllustrations(section: HTMLElement): void {
  const html = document.documentElement;
  if (html.hasAttribute('data-yy-image-page')) return;
  const illustrations = Array.from(section.querySelectorAll(mediaSelector)).filter((media) =>
    !media.parentElement?.closest(mediaSelector) && !media.closest(footnoteSelector));
  if (!illustrations.length) return;

  const first = firstVisualNode(section);
  const horizontal = html.getAttribute('data-yy-writing') !== 'vertical' && getComputedStyle(section).writingMode === 'horizontal-tb';
  let widthSelectors: MediaStyleRule[] | undefined;
  const fullWidthSelectors = (): MediaStyleRule[] => {
    if (widthSelectors) return widthSelectors;
    widthSelectors = [];
    for (const sheet of document.styleSheets) {
      if (sheet.disabled || (sheet.media.mediaText && !matchMedia(sheet.media.mediaText).matches)) continue;
      try {
        widthSelectors.push(...fullWidthRules(sheet.cssRules));
      } catch {
        // A publisher stylesheet can be inaccessible through CSSOM.
      }
    }
    return widthSelectors;
  };

  for (const media of illustrations) {
    const style = getComputedStyle(media);
    if (style.display === 'none' || style.position === 'absolute' || style.position === 'fixed') continue;
    const wrappers: Element[] = [];
    for (let parent = media.parentElement; parent && parent !== section; parent = parent.parentElement) {
      if (!section.contains(parent) || parent.textContent?.trim() || parent.matches('td, th, table') ||
          illustrations.some((other) => other !== media && parent!.contains(other))) break;
      wrappers.push(parent);
    }
    const parent = media.parentElement;
    const inline = style.display.startsWith('inline');
    const hasFullWidthDeclaration = declaredFullWidth(media, fullWidthSelectors);
    const flow = (wrappers[wrappers.length - 1] ?? media).parentElement;
    const inText = ((parent !== section && parent?.textContent?.trim()) ||
      flow?.matches('p, span, a, em, strong, b, i, h1, h2, h3, h4, h5, h6, td') && flow.textContent?.trim());
    if (explicitlyInline(media, fullWidthSelectors) || (inline && inText && !hasFullWidthDeclaration)) continue;
    media.setAttribute(artworkAttr, '1');
    for (const wrapper of wrappers) wrapper.setAttribute(wrapperAttr, '1');

    if (!horizontal || media.tagName !== 'IMG') continue;
    // A standalone image can bleed only through its own wrappers, never through a text box or float.
    const outer = wrappers[wrappers.length - 1] ?? media;
    if (outer.parentElement !== section || [media, ...wrappers].some((element) => {
      const css = getComputedStyle(element);
      return css.float !== 'none' || css.position === 'absolute' || css.position === 'fixed';
    })) continue;
    if (wrappers.some((wrapper) => {
      const css = getComputedStyle(wrapper);
      if (css.display === 'inline' || css.display === 'contents') return false;
      const box = wrapper.getBoundingClientRect();
      const inset = parseFloat(css.paddingLeft) + parseFloat(css.paddingRight) +
        parseFloat(css.borderLeftWidth) + parseFloat(css.borderRightWidth);
      return Math.abs(box.width - section.clientWidth) > 1 || inset > 1 || css.transform !== 'none';
    })) continue;
    if (!hasFullWidthDeclaration && !wrappers.some((element) => declaredFullWidth(element, fullWidthSelectors))) continue;
    media.setAttribute(bleedAttr, media === first ? 'horizontal-top' : 'horizontal');
  }
}
