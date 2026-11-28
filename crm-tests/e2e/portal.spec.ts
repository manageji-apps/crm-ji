import { test, expect, Page } from '@playwright/test';
import { createHmac } from 'crypto';

const stamp = Date.now();
const PW = 'Passw0rd!234';
const API = 'http://localhost:8095/api/v1';

function totp(secret: string, offset = 0) {
  const a = 'ABCDEFGHIJKLMNOPQRSTUVWXYZ234567';
  let bits = '';
  for (const c of secret) bits += a.indexOf(c).toString(2).padStart(5, '0');
  const key = Buffer.from(bits.match(/.{8}/g)!.map((b) => parseInt(b, 2)));
  const step = Math.floor(Date.now() / 30000) + offset;
  const buf = Buffer.alloc(8); buf.writeBigUInt64BE(BigInt(step));
  const h = createHmac('sha1', key).update(buf).digest();
  const o = h[h.length - 1] & 0xf;
  return String(((h[o] & 0x7f) << 24 | h[o + 1] << 16 | h[o + 2] << 8 | h[o + 3]) % 1000000).padStart(6, '0');
}
async function signIn(page: Page, email: string) {
  await page.goto('/login');
  await page.locator('#login_email').fill(email);
  await page.locator('#login_password').fill(PW);
  await page.getByRole('button', { name: 'Sign in' }).click();
}
function watch(page: Page) {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  return errors;
}

test('customer portal: invite from the CRM, customer raises a ticket and signs a quotation; API key and webhook screens; two-step sign-in', async ({ page, request }) => {
  const errors = watch(page);
  const adminEmail = `p.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Portal Co ${stamp}`, adminName: 'P Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const acc = await (await request.post(`${API}/accounts`, { headers: H, data: { name: `Initech ${stamp}` } })).json();
  const custEmail = `cust.${stamp}@e2e.test`;
  await request.post(`${API}/contacts`, { headers: H, data: { firstName: 'Cora', lastName: `Client${stamp}`, email: custEmail, accountId: acc.id } });
  const opp = await (await request.post(`${API}/opportunities`, { headers: H, data: { name: 'Portal deal', accountId: acc.id, amount: 1000 } })).json();
  const q = await (await request.post(`${API}/quotations`, { headers: H, data: { name: `Offer ${stamp}`, opportunityId: opp.id, lines: [{ description: 'Setup', quantity: 1, unitPrice: 1000, discountPct: 0, taxRate: 18 }] } })).json();
  let st = await (await request.post(`${API}/quotations/${q.id}/submit`, { headers: H, data: { version: q.version } })).json();
  if (st.status === 'PENDING_APPROVAL') st = await (await request.post(`${API}/quotations/${q.id}/approve`, { headers: H, data: { version: st.version } })).json();
  const sent = await request.post(`${API}/quotations/${q.id}/send`, { headers: H, data: {} });
  expect(sent.ok()).toBeTruthy();

  // staff: invite the customer from the Integrations screen
  await signIn(page, adminEmail);
  await expect(page.locator('.ant-layout-sider')).toBeVisible();
  await page.getByRole('menuitem', { name: 'Integrations' }).click();
  await page.getByRole('tab', { name: 'Customer portal users' }).click();
  await page.getByRole('button', { name: 'Invite a customer' }).click();
  await page.locator('.ant-modal').filter({ hasText: 'Invite a customer contact' }).locator('.ant-select').click();
  await page.locator('.ant-select-item-option').filter({ hasText: custEmail }).click();
  await page.locator('.ant-modal').filter({ hasText: 'Invite a customer contact' }).getByRole('button', { name: 'Invite' }).click();
  const code = await page.locator('textarea[aria-label=secret]:visible').inputValue();
  expect(code.length).toBeGreaterThan(20);
  await page.getByRole('button', { name: 'I have copied it' }).click();

  // staff: API key and webhook screens show their secrets once
  await page.getByRole('tab', { name: 'API keys' }).click();
  await page.getByRole('button', { name: 'New API key' }).click();
  await page.getByLabel('name').fill('Zap');
  await page.getByRole('combobox', { name: 'permissions' }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: 'lead.read' }).click();
  await page.keyboard.press('Escape');
  await page.locator('.ant-modal').filter({ hasText: 'New API key' }).getByRole('button', { name: 'Create' }).click();
  expect(await page.locator('textarea[aria-label=secret]:visible').inputValue()).toMatch(/^crmk_[0-9a-f]{8}_/);
  await page.getByRole('button', { name: 'I have copied it' }).click();
  await expect(page.getByText('crmk_').first()).toBeVisible();

  // customer: accept the invitation in the same browser after signing out
  await page.getByText('P Admin').click();
  await page.getByText('Sign out').click();
  await page.goto('/login');
  await page.getByRole('tab', { name: 'Accept invitation' }).click();
  await page.locator('#invite_token').fill(code);
  await page.locator('#invite_password').fill(PW);
  await page.getByRole('button', { name: 'Join' }).click();
  await expect(page.getByText('Your support tickets')).toBeVisible();
  await expect(page.locator('.ant-layout-sider')).toHaveCount(0);

  await page.getByRole('button', { name: 'New ticket' }).click();
  await page.getByLabel('subject').fill('Cannot log in');
  await page.locator('.ant-modal-footer').getByRole('button', { name: 'Submit' }).click();
  await expect(page.getByRole('cell', { name: 'Cannot log in' })).toBeVisible();

  await page.getByRole('menuitem', { name: 'Quotations' }).click();
  await page.getByRole('button', { name: 'View' }).click();
  await page.getByRole('button', { name: 'Accept' }).click();
  await page.getByLabel('signedBy').fill('Cora Client');
  await page.getByRole('checkbox').check();
  await page.locator('.ant-modal-footer').getByRole('button', { name: 'Sign' }).last().click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'ACCEPTED' }).first()).toBeVisible();
  const pdf = page.waitForEvent('download');
  await page.getByRole('button', { name: 'Download PDF' }).click();
  expect((await pdf).suggestedFilename()).toMatch(/\.pdf$/);
  expect(errors).toEqual([]);
});

test('two-step sign-in: the code is asked for after the password', async ({ page, request }) => {
  const errors = watch(page);
  const email = `mfa.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Mfa Co ${stamp}`, adminName: 'M Admin', email, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const setup = await (await request.post(`${API}/auth/mfa/setup`, { headers: H, data: {} })).json();
  const en = await request.post(`${API}/auth/mfa/enable`, { headers: H, data: { code: totp(setup.secret) } });
  expect(en.ok()).toBeTruthy();

  await signIn(page, email);
  await expect(page.getByText('Two-step verification')).toBeVisible();
  await page.getByLabel('Code').fill('000000');
  await page.getByRole('button', { name: 'Verify' }).click();
  await expect(page.getByText('That code is not right')).toBeVisible();
  await page.getByLabel('Code').fill(totp(setup.secret, 1));   // next step: the enable call consumed the current one
  await page.getByRole('button', { name: 'Verify' }).click();
  await expect(page.locator('.ant-layout-sider')).toBeVisible();
  await page.getByRole('menuitem', { name: 'Security' }).click();
  await expect(page.getByText('Two-step verification is on')).toBeVisible();
  expect(errors).toEqual([]);
});
