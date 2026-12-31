// Publisher background art (原排版): the book's html/body background image or gradient moves to a
// fixed viewport layer (the reader's own <yy-bg>, unused in original layout). Painted directly on
// html/body, a backdrop either reaches only the first column of a horizontal page strip or is
// stretched over a whole scrolled chapter; the fixed layer always shows the art as authored.

type SavedProperty = { value: string; priority: string };
type Snapshot = Map<string, SavedProperty>;

const backgroundProps = [
  'background-color',
  'background-image',
  'background-size',
  'background-position',
  'background-repeat',
  'background-origin',
  'background-clip',
  'background-blend-mode',
] as const;

const layerAttr = 'data-yy-publisher-bg';
const saved = new Map<Element, Snapshot>();
let createdLayer: Element | null = null;

function remember(element: Element, property: string): void {
  let snapshot = saved.get(element);
  if (!snapshot) {
    snapshot = new Map();
    saved.set(element, snapshot);
  }
  if (snapshot.has(property)) return;
  const style = (element as HTMLElement).style;
  snapshot.set(property, { value: style.getPropertyValue(property), priority: style.getPropertyPriority(property) });
}

/** Writes back every inline value this module changed, and drops a layer it created itself. */
function restore(): void {
  for (const [element, snapshot] of saved) {
    const style = (element as HTMLElement).style;
    for (const [property, { value, priority }] of snapshot) {
      if (value) style.setProperty(property, value, priority);
      else style.removeProperty(property);
    }
  }
  saved.clear();
  if (createdLayer) {
    createdLayer.remove();
    createdLayer = null;
  }
  const reused = document.querySelector('yy-bg[' + layerAttr + ']');
  if (reused) reused.removeAttribute(layerAttr);
}

/**
 * Re-applies the publisher backdrop on every measurement. Idempotent: the previous application is
 * undone first, and nothing happens outside original layout (so ordinary mode is never touched).
 */
export function applyOriginalBackground(): void {
  const root = document.documentElement;
  restore();
  if (!root.hasAttribute('data-yy-original-layout')) return;
  const body = document.body;
  if (!body) return;

  // html paints first and hides body's backdrop when it has one of its own; otherwise body's
  // background propagates to the canvas. Take the first element that actually has art.
  let source: Element | null = null;
  for (const element of [root, body]) {
    const image = getComputedStyle(element).backgroundImage;
    if (image && image !== 'none') {
      source = element;
      break;
    }
  }
  if (!source) return;
  const computed = getComputedStyle(source);

  let layer = document.querySelector<HTMLElement>('yy-bg');
  if (!layer) {
    // Preview documents never call initLayout; build the layer they lack.
    layer = document.createElement('yy-bg');
    layer.setAttribute('aria-hidden', 'true');
    root.appendChild(layer);
    createdLayer = layer;
  }
  layer.setAttribute(layerAttr, '1');
  for (const prop of backgroundProps) {
    const value = computed.getPropertyValue(prop);
    layer.style.setProperty(prop, value && value !== 'none' ? value : prop === 'background-color' ? 'transparent' : value || 'initial');
  }
  layer.style.setProperty('background-image', computed.backgroundImage);

  // Both elements must be transparent: the fixed layer sits behind in-flow content and any
  // remaining body background color would paint over it.
  for (const element of [root, body]) {
    remember(element, 'background-image');
    remember(element, 'background-color');
    (element as HTMLElement).style.setProperty('background-image', 'none', 'important');
    (element as HTMLElement).style.setProperty('background-color', 'transparent', 'important');
  }
}
