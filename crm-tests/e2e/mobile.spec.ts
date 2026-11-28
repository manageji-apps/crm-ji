import { test, expect, Page } from '@playwright/test';

// The Flutter app, built for the web (flutter build web) and served on :3000, driven through its accessibility tree.
// serve:  cd CRM-Ji-Mobile-App/build/web && python -m http.server 3000
const APP = process.env.CRM_MOBILE ?? 'http://localhost:3000';
const API = 'http://localhost:8095/api/v1';
const PW = 'Passw0rd!234';
const stamp = Date.now();

async function enableTree(page: Page) {
  await page.locator('flt-semantics-placeholder').first().evaluate((el: HTMLElement) => el.click());   // turn on the accessibility tree
}
async function openApp(page: Page) {
  await page.goto(APP);
  await enableTree(page);
  await expect(page.getByRole('button', { name: 'Sign in' })).toBeVisible({ timeout: 20_000 });
}
/** Flutter's tree can lag behind a full-screen change; reloading also proves the session survives an app restart. */
async function restart(page: Page) {
  await page.waitForTimeout(2500);
  await page.reload();
  await enableTree(page);
}
/** Flutter draws text on a canvas; the same text is exposed in the accessibility tree as a label or as content. */
function has(page: Page, text: string) {
  return page.locator(`[aria-label*="${text}"], flt-semantics:has-text("${text}")`).first();
}
async function type(page: Page, label: string, text: string) {
  const f = page.getByRole('textbox', { name: label });
  await f.click();
  await page.keyboard.press('Control+A');
  await page.keyboard.type(text);
}

test('the mobile app: sign in, work offline, sync, resolve nothing silently, sign out erases the device', async ({ page, context, request }) => {
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Phone Co ${stamp}`, adminName: 'P Admin', email: `p.admin.${stamp}@e2e.test`, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const seller = `sam.${stamp}@e2e.test`;
  const inv = await (await request.post(`${API}/users/invite`, { headers: H, data: { email: seller, fullName: 'Sam Phone', roleCodes: ['SALES_EXEC'] } })).json();
  expect((await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } })).ok()).toBeTruthy();
  const tok = (await (await request.post(`${API}/auth/login`, { data: { email: seller, password: PW } })).json()).accessToken;
  const SH = { Authorization: `Bearer ${tok}` };
  await request.post(`${API}/leads`, { headers: SH, data: { name: 'Dana Phone Lead', company: 'Acme', email: 'dana@acme.test' } });
  await request.post(`${API}/tasks`, { headers: SH, data: { subject: 'Prepare the quote' } });

  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));

  await openApp(page);
  // --- sign in: wrong password is explained
  await type(page, 'Server address', 'http://localhost:8095');
  await type(page, 'E-mail', seller);
  await type(page, 'Password', 'wrong-password');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByText('E-mail or password is not correct.')).toBeVisible();
  await type(page, 'Password', PW);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await restart(page);                                   // stays signed in after a restart
  await expect(has(page, 'Prepare the quote')).toBeVisible({ timeout: 20_000 });

  // --- offline: create a task; it is visible at once and marked as waiting
  await context.setOffline(true);
  await page.getByRole('button', { name: 'New task' }).click();
  await type(page, 'Title', 'Visit the Acme site');
  await page.getByRole('button', { name: 'Save' }).click();
  await expect(has(page, 'Visit the Acme site')).toBeVisible();
  await page.getByRole('button', { name: 'Sync now' }).click();
  await expect(has(page, '1 change(s) waiting to be sent')).toBeVisible({ timeout: 20_000 });
  const before = await (await request.get(`${API}/tasks?size=50`, { headers: SH })).json();
  expect(before.items.map((t: any) => t.subject)).not.toContain('Visit the Acme site');   // really not on the server yet

  // --- back online: it is sent exactly once
  await context.setOffline(false);
  await page.getByRole('button', { name: 'Sync now' }).click();
  await expect(has(page, 'waiting to be sent')).toHaveCount(0, { timeout: 20_000 });
  const after = await (await request.get(`${API}/tasks?size=50`, { headers: SH })).json();
  expect(after.items.filter((t: any) => t.subject === 'Visit the Acme site')).toHaveLength(1);

  // --- leads are cached and readable
  await page.getByRole('tab', { name: /Leads/ }).click();
  await expect(has(page, 'Dana Phone Lead')).toBeVisible();

  // --- the account screen is honest, and signing out erases the device
  await page.getByRole('tab', { name: /Account/ }).click();
  await expect(has(page, 'Saved data is encrypted')).toBeVisible();
  await page.getByRole('button', { name: /Sign out and erase data/ }).click();
  await page.getByRole('button', { name: 'Sign out', exact: true }).click();
  await expect(page.getByRole('button', { name: 'Sign in' })).toBeVisible();
  const leftovers = await page.evaluate(() => Object.keys(localStorage).filter((k) => /vault|auth/i.test(k)));
  expect(leftovers, 'nothing from the session may stay in browser storage').toEqual([]);
  expect(errors, errors.join('\n')).toEqual([]);
});
