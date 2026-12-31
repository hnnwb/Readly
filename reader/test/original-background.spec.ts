import { test, expect, open } from './util';
import type { Page } from '@playwright/test';

const doc = 'original-background/s/0.html';

function prose(pages = 6): string {
  let out = '';
  for (let i = 0; i < pages * 12; i++) {
    out += '<p>第' + i + '段 这一段文字用来撑起整章内容，逐栏排开，确认每一页都有出版背景图。</p>';
  }
  return out;
}

async function serve(
  page: Page,
  options: { css?: string; html?: string; attrs?: string; mode?: string } = {},
): Promise<void> {
  await page.route((url) => url.pathname === '/book/' + doc, (route) => route.fulfill({
    contentType: 'text/html; charset=utf-8',
    body: '<!doctype html><html ' + (options.attrs ?? 'data-yy-original-layout="1"') +
      ' data-yy-mode="' + (options.mode ?? 'paginated') + '" data-yy-paging="native"><head><style>' +
      (options.css ?? '') + '</style><link rel="stylesheet" href="/app/reader.css"></head><body>' +
      '<main id="yy-content" data-section="0">' + (options.html ?? prose()) + '</main>' +
      '<script src="/app/reader.js"></script></body></html>',
  }));
}

const art = 'linear-gradient(160deg, #fdf6e3 0%, #e8d5a3 60%, #c9a86a 100%), url("/book/image/r/images/wide.png")';

test('original layout keeps the publisher backdrop on every page of a paginated chapter', async ({ page }) => {
  await serve(page, { css: 'body { background: ' + art + ' no-repeat center / cover; }' });
  await open(page, doc);
  const layer = page.locator('yy-bg[data-yy-publisher-bg]');
  await expect(layer).toBeVisible();
  const { width, height } = page.viewportSize()!;
  const box = (await layer.boundingBox())!;
  expect(box).toMatchObject({ x: 0, y: 0, width, height });
  expect((await layer.evaluate((el) => getComputedStyle(el).backgroundImage)) ?? '').toContain('linear-gradient');
  // html/body no longer paint the art themselves.
  expect(await page.evaluate(() => getComputedStyle(document.documentElement).backgroundImage)).toBe('none');
  expect(await page.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none');
  expect(await page.evaluate(() => getComputedStyle(document.body).backgroundColor)).toBe('rgba(0, 0, 0, 0)');

  const pageCount = await page.evaluate(() => window.yy.geometry().pageCount);
  expect(pageCount).toBeGreaterThan(1);
  for (let p = 1; p < pageCount; p++) {
    await page.evaluate((i) => window.yy.scrollToPage(i, false), p);
    const at = (await layer.boundingBox())!;
    expect(at).toMatchObject({ x: 0, y: 0, width, height });
    // Text still flows in its column above the layer on every page.
    const hasVisibleProse = await page.evaluate(() => {
      const vw = window.innerWidth;
      return Array.from(document.querySelectorAll('#yy-content p')).some((p) => {
        const r = p.getBoundingClientRect();
        return r.left >= 24 && r.left < vw && r.right > 0 && r.height > 0;
      });
    });
    expect(hasVisibleProse).toBe(true);
  }
});

test('original layout pins the publisher backdrop while a scrolled chapter is read through', async ({ page }) => {
  await serve(page, {
    mode: 'scrolled',
    css: 'body { background: linear-gradient(180deg, #123, #abc) fixed; }',
    html: prose(8),
  });
  await open(page, doc);
  const layer = page.locator('yy-bg[data-yy-publisher-bg]');
  await expect(layer).toBeVisible();
  const { width, height } = page.viewportSize()!;
  const docHeight = await page.evaluate(() => document.documentElement.scrollHeight);
  expect(docHeight).toBeGreaterThan(height * 4);
  for (const fraction of [0.5, 1] as const) {
    await page.evaluate((f) => window.scrollTo(0, (document.documentElement.scrollHeight - window.innerHeight) * f), fraction);
    const box = (await layer.boundingBox())!;
    expect(box).toMatchObject({ x: 0, y: 0, width, height });
  }
  expect(await page.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none');

  // The neighbour preview carries its own backdrop layer too.
  await page.evaluate((path) => window.yy.setContinuousNeighbors(null, '/book/' + path + '?yy-preview=1'), doc);
  const frame = page.locator('.yy-continuous-preview iframe');
  await expect(frame).toHaveAttribute('data-yy-shown', '1');
  const previewLayer = frame.contentFrame().locator('yy-bg[data-yy-publisher-bg]');
  await expect(previewLayer).toBeVisible();
  expect(await previewLayer.evaluate((el) => getComputedStyle(el).backgroundImage)).toContain('linear-gradient');
  const previewFrame = page.frames().find((f) => f.url().includes('yy-preview=1'));
  expect(previewFrame).toBeTruthy();
  expect(await previewFrame!.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none');
});

test('default mode is untouched and switching original layout off restores the painted backgrounds', async ({ page }) => {
  await serve(page, { attrs: '', css: 'body { background: ' + art + '; }' });
  await open(page, doc);
  await expect(page.locator('yy-bg')).toBeHidden();
  expect(await page.evaluate(() => document.querySelectorAll('yy-bg').length)).toBe(1); // initLayout's own marker
  expect(await page.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none'); // reader paper wins

  await page.evaluate(() => {
    document.documentElement.setAttribute('data-yy-original-layout', '1');
    window.yy.relayout();
  });
  const layer = page.locator('yy-bg[data-yy-publisher-bg]');
  await expect(layer).toBeVisible();
  expect((await layer.evaluate((el) => getComputedStyle(el).backgroundImage)) ?? '').toContain('linear-gradient');

  await page.evaluate(() => {
    document.documentElement.removeAttribute('data-yy-original-layout');
    window.yy.relayout();
  });
  await expect(page.locator('yy-bg[data-yy-publisher-bg]')).toHaveCount(0);
  // The inline override is gone; the stylesheet's declaration applies again.
  expect(await page.evaluate(() => document.body.style.getPropertyValue('background-image'))).toBe('');
  expect(await page.evaluate(() => getComputedStyle(document.body).backgroundImage)).toBe('none');
});
