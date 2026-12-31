import { test, expect, open } from './util';
import type { Page } from '@playwright/test';

const doc = 'original-prose/s/0.html';
const image = '/book/image/r/images/wide.png';

async function serve(page: Page, content: string): Promise<void> {
  await page.route((url) => url.pathname === '/book/' + doc, (route) => route.fulfill({
    contentType: 'text/html; charset=utf-8',
    body: '<!doctype html><html data-yy-original-layout="1" data-yy-mode="paginated" data-yy-paging="native">' +
      '<head><style>#yy-content { font: 20px/36px serif; } p, blockquote { margin: 0; }</style>' +
      '<link rel="stylesheet" href="/app/reader.css"></head><body><main id="yy-content" data-section="0">' +
      content + '</main><script src="/app/reader.js"></script></body></html>',
  }));
}

test('original layout raises publisher-shrunk text to the body size', async ({ page }) => {
  await serve(page, '<div id="card" style="font-size:0.55em"><p id="tight" style="line-height:130%"><span class="s" id="blurb">Blurb in a small publisher card.</span></p></div>' +
    '<p><span class="s" id="body">Ordinary body text.</span></p>' +
    '<h2 id="head" style="font-size:0.78em"><span class="s" id="chapter">Chapter 1</span> ' +
    '<b style="font-size:1.3em"><span class="s" id="name">Name</span></b></h2>' +
    '<p><span class="s" id="big" style="font-size:1.2em">Larger emphasis.</span></p>');
  await open(page, doc);
  // The 16px root is the body size; the 0.55em card is raised to it.
  await expect(page.locator('#blurb')).toHaveCSS('font-size', '16px');
  // Relative line-height follows the raised block size instead of staying at 0.55em's 14.3px.
  expect(parseFloat(await page.locator('#tight').evaluate((el) => getComputedStyle(el).lineHeight))).toBeCloseTo(20.8, 2);
  await expect(page.locator('#body')).toHaveCSS('font-size', '20px');
  await expect(page.locator('#big')).toHaveCSS('font-size', '24px');
  // A block that already holds publisher-sized larger text keeps its scale and hierarchy.
  await expect(page.locator('#chapter')).toHaveCSS('font-size', /^15\.6/);
  await expect(page.locator('#name')).toHaveCSS('font-size', /^20\.28/);
  await expect(page.locator('#head')).toHaveCSS('font-size', /^15\.6/);
});

test('original layout narrows a publisher frame so a raised card stays on one page', async ({ page }) => {
  const paras = [
    '一个梦想进入武府圣地的普通少年，立志追求极致武学。',
    '然而面对竞争激烈的考核，又有世家子弟的借势压人，小小平凡少年如何立足？',
    '宗门传承严格保密，核心功法概不外传，在功法传承如此难得的天衍大陆，即便进了武府和宗门，想学到顶级武学又谈何容易？',
    '来自神域的小小魔方，展开一个强者的世界。',
    '功法要学就学最顶尖。',
    '生活职业要选就选别人都不会的。',
    '热血的对决，天才的竞争，三尺枪芒，千里直驱，武道极致，独步天下！',
  ];
  await serve(page, '<div id="frame" style="width:300px;margin:1em auto;border:60px solid transparent;' +
    'border-image:url(' + image + ') 225 stretch">' +
    paras.map((t) => '<p style="font-size:0.55em;line-height:130%;margin:1em 0">' + t + '</p>').join('') + '</div>');
  await open(page, doc);
  const frame = page.locator('#frame');
  await expect(page.locator('#frame p').first()).toHaveCSS('font-size', '16px');
  // Narrowed frame keeps the card whole instead of splitting it across two pages.
  expect(parseFloat(await frame.evaluate((el) => getComputedStyle(el).borderTopWidth))).toBeLessThan(60);
  expect(await frame.evaluate((el) => el.getClientRects().length)).toBe(1);
  expect(await page.evaluate(() => window.yy.geometry().pageCount)).toBe(1);
});

test('original layout keeps footnote markers inline at up to 1.2em', async ({ page }) => {
  await serve(page, '<p id="plain">A line of prose <sup>1</sup></p><p id="annotated">A line of prose ' +
    '<sup><img id="sup" src="' + image + '" width="72" height="72"></sup>' +
    '<a href="#Footnote-1"><img id="link" src="' + image + '" style="display:block;width:72px;height:72px"></a>' +
    '<img id="class" class="FootnoteMark" src="' + image + '" style="display:block;width:72px;height:72px">' +
    '<a class="yy-noteref" href="#n"><img id="small" src="' + image + '" width="11" height="9"></a></p>');
  await open(page, doc);
  for (const id of ['sup', 'link', 'class', 'small']) {
    const marker = page.locator('#' + id);
    await expect(marker).toHaveCSS('display', 'inline-block');
    await expect(marker).toHaveCSS('object-fit', 'contain');
    await expect(marker).not.toHaveAttribute('data-yy-illustration');
    const { box, cap } = await marker.evaluate((img) => ({
      box: img.getBoundingClientRect().toJSON(), cap: 1.2 * parseFloat(getComputedStyle(img).fontSize),
    }));
    expect(box.width).toBeLessThanOrEqual(cap + 0.05);
    expect(box.height).toBeLessThanOrEqual(cap + 0.05);
  }
  expect(await page.locator('#small').boundingBox()).toMatchObject({ width: 11, height: 9 });
  expect((await page.locator('#annotated').boundingBox())!.height).toBe((await page.locator('#plain').boundingBox())!.height);
});

test('original pagination opens a quote that cuts through a line and restores publisher heights when disabled', async ({ page }) => {
  const lines = 'First line of the quote.<br>Second line of the quote.<br><span id="end">Last line.</span>';
  await serve(page, '<blockquote id="quote" style="height:48px!important;max-height:48px;overflow:hidden">' + lines +
    '</blockquote><blockquote id="clip" style="height:48px;overflow:clip">One.<br>Two.<br>Three.</blockquote>' +
    '<blockquote id="aligned" style="height:36px;overflow:clip">Visible line.<br>Hidden line.</blockquote>' +
    '<div id="aside" aria-hidden="true" style="height:48px;overflow:hidden">One.<br>Two.<br>Three.</div>');
  await open(page, doc);
  const quote = page.locator('#quote');
  await expect(quote).toHaveCSS('max-height', 'none');
  expect(await quote.evaluate((el) => el.scrollHeight)).toBe(await quote.evaluate((el) => el.clientHeight));
  const quoteBox = (await quote.boundingBox())!;
  const lastLine = (await page.locator('#end').boundingBox())!;
  expect(lastLine.y + lastLine.height).toBeLessThanOrEqual(quoteBox.y + quoteBox.height);
  await expect(page.locator('#clip')).toHaveCSS('height', '108px');
  await expect(page.locator('#aligned')).toHaveCSS('height', '36px');
  await expect(page.locator('#aside')).toHaveCSS('height', '48px');

  await page.evaluate(() => {
    document.documentElement.removeAttribute('data-yy-original-layout');
    window.yy.relayout();
  });
  await expect(quote).toHaveCSS('height', '48px');
  await expect(quote).toHaveCSS('max-height', '48px');
  expect(await quote.evaluate((el) => el.style.getPropertyPriority('height'))).toBe('important');
});

test('original pagination lets a tall overflow-hidden passage span columns', async ({ page, browserName }) => {
  const paragraphs = Array.from({ length: 44 }, (_, i) => '<p>Line ' + (i + 1) + ' of the passage.</p>').join('');
  await serve(page, '<section id="passage" style="display:block;overflow-x:clip;overflow-y:hidden!important">' +
    paragraphs + '<p id="last">End of the passage.</p></section>');
  await open(page, doc);
  const passage = page.locator('#passage');
  if (browserName === 'chromium') {
    await expect(passage).toHaveCSS('display', 'flow-root');
    await expect(passage).toHaveCSS('overflow', 'visible');
  } else {
    // WebKit already fragments this block. Preserve its publisher styles.
    await expect(passage).toHaveCSS('display', 'block');
    await expect(passage).toHaveCSS('overflow-y', 'hidden');
  }
  const count = await page.evaluate(() => window.yy.geometry().pageCount);
  expect(count).toBe(3);
  expect(await passage.evaluate((el) => el.getClientRects().length)).toBe(count);
  await page.evaluate((index) => window.yy.scrollToPage(index, false), count - 1);
  const lastLine = (await page.locator('#last').boundingBox())!;
  expect(lastLine.x).toBeGreaterThanOrEqual(0);
  expect(lastLine.x + lastLine.width).toBeLessThanOrEqual(page.viewportSize()!.width);
  expect(lastLine.y + lastLine.height).toBeLessThanOrEqual(page.viewportSize()!.height);

  await page.evaluate(() => window.yy.applySettings({ mode: 'scrolled' }));
  await expect(passage).toHaveCSS('display', 'block');
  await expect(passage).toHaveCSS('overflow-y', 'hidden');
  expect(await passage.evaluate((el) => [el.style.overflowX, el.style.getPropertyPriority('overflow-y')])).toEqual(['clip', 'important']);
});
