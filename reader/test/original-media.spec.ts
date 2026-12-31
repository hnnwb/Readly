import { test, expect, open } from './util';
import type { Page } from '@playwright/test';

const doc = 'original-illustrations/s/0.html';
const wide = '/book/image/r/images/wide.png';
const tall = '/book/image/r/images/tall.png';

async function serve(page: Page, content: string, attrs = '', css = ''): Promise<void> {
  await page.route((url) => url.pathname === '/book/' + doc, (route) => route.fulfill({
    contentType: 'text/html; charset=utf-8',
    body: '<!doctype html><html data-yy-original-layout="1" data-yy-mode="paginated" ' +
      'data-yy-paging="native"><head><style>' + css + '</style><link rel="stylesheet" href="/app/reader.css">' +
      '</head><body><main id="yy-content" data-section="0" ' + attrs + '>' + content +
      '</main><script src="/app/reader.js"></script></body></html>',
  }));
}

test('original layout bleeds a publisher full-width opening illustration and keeps the following prose on the first page', async ({ page }) => {
  await serve(page, '<div><img id="lead" src="' + wide + '"></div><h2>Title</h2><p>Prose <span><img id="inline" ' +
      'src="' + wide + '" width="16" height="9"></span> continues.</p>' +
      '<div><img id="later" src="' + wide + '"></div>', '', '#lead, #later { width: 100%; }');
  await open(page, doc);
  const lead = page.locator('#lead');
  const later = page.locator('#later');
  await expect(lead).toHaveAttribute('data-yy-media-bleed', 'horizontal-top');
  await expect(later).toHaveAttribute('data-yy-media-bleed', 'horizontal');
  const { width, height } = page.viewportSize()!;
  const box = (await lead.boundingBox())!;
  expect(box).toMatchObject({ x: 0, y: 0, width });
  expect(box.height).toBeCloseTo(width * 700 / 1200, 1);
  expect((await later.boundingBox())!).toMatchObject({ x: 0, width });
  const title = (await page.locator('h2').boundingBox())!;
  const prose = (await page.locator('p').boundingBox())!;
  expect(title.y).toBeGreaterThanOrEqual(box.height);
  expect(prose.y).toBeGreaterThan(title.y);
  expect(prose.y + prose.height).toBeLessThan(height);
  expect(await page.evaluate(() => window.yy.geometry().pageCount)).toBe(1);
  await expect(page.locator('#inline')).toHaveCSS('display', 'inline');
  await expect(page.locator('#inline')).not.toHaveAttribute('data-yy-illustration');

  await open(page, 'pride/s/3.html', { mode: 'scrolled' });
  await page.evaluate((path) => window.yy.setContinuousNeighbors(null, '/book/' + path + '?yy-preview=1'), doc);
  const frame = page.locator('.yy-continuous-preview iframe');
  await expect(frame).toHaveAttribute('data-yy-shown', '1');
  const preview = frame.contentFrame().locator('#lead');
  await expect(preview).toHaveAttribute('data-yy-media-bleed', 'horizontal-top');
  expect(await preview.evaluate((img) => {
    const { x, y, width, height } = img.getBoundingClientRect();
    return { x, y, width, height };
  })).toEqual(box);
});

test('original layout fits two tall illustrations without cutting their artwork or changing page order', async ({ page }) => {
  await serve(page, '<div class="art"><img id="first" src="' + tall + '" width="500" height="1400"></div>' +
      '<div class="art"><img id="second" src="' + tall + '" width="500" height="1400"></div>',
    'data-kind="image"', '.art { height: 100px; overflow: hidden; }');
  await open(page, doc);
  const { width, height } = page.viewportSize()!;
  const columnHeight = height - 56 - 88;
  await expect(page.locator('html')).not.toHaveAttribute('data-yy-image-page');
  await expect(page.locator('.art').first()).toHaveCSS('break-inside', 'avoid');
  await expect(page.locator('.art').first()).toHaveCSS('overflow', 'visible');
  expect(await page.evaluate(() => window.yy.geometry().pageCount)).toBe(2);
  for (const [index, id] of ['#first', '#second'].entries()) {
    await page.evaluate((i) => window.yy.scrollToPage(i, false), index);
    const img = page.locator(id);
    await expect(img).toHaveCSS('object-fit', 'contain');
    const box = (await img.boundingBox())!;
    expect(box.x).toBe(24);
    expect(box.x + box.width).toBeLessThanOrEqual(width - 24);
    expect(box.y).toBe(56);
    expect(box.height).toBe(columnHeight);
  }
});
