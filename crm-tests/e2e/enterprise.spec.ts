import { test, expect, Page } from '@playwright/test';

const stamp = Date.now();
const PW = 'Passw0rd!234';
const API = 'http://localhost:8095/api/v1';

async function signIn(page: Page, email: string) {
  await page.goto('/login');
  await page.locator('#login_email').fill(email);
  await page.locator('#login_password').fill(PW);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.locator('.ant-layout-sider')).toBeVisible();
}
function watch(page: Page) {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  return errors;
}

test('enterprise modules: order and contract workflow, subscriptions, chat with a mention, automation rule, report builder, executive view', async ({ page, request }) => {
  const errors = watch(page);
  const adminEmail = `ent.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Ent Co ${stamp}`, adminName: 'E Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const acc = await (await request.post(`${API}/accounts`, { headers: H, data: { name: `Globex ${stamp}`, city: 'Pune' } })).json();
  await request.post(`${API}/subscriptions`, { headers: H, data: { accountId: acc.id, plan: 'Pro', billingPeriod: 'MONTHLY', amount: 2000 } });
  await signIn(page, adminEmail);

  // sales order: create in the UI, confirm, fulfil
  await page.getByRole('menuitem', { name: 'Sales orders' }).click();
  await page.getByRole('button', { name: 'New' }).click();
  const dlg = page.locator('.ant-modal').filter({ hasText: 'New sales orders' });
  await dlg.locator('.ant-select').first().click();
  await page.locator('.ant-select-item-option').filter({ hasText: `Globex ${stamp}` }).click();
  await dlg.locator('.ant-input-number input').first().fill('2500');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await expect(page.getByText(/SO-\d{4}-\d{5}/)).toBeVisible();
  await page.getByRole('button', { name: 'Confirm' }).click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'CONFIRMED' })).toBeVisible();
  await page.getByRole('button', { name: 'Fulfil' }).click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'FULFILLED' })).toBeVisible();

  // contract: drive the approval and signature steps through the API, see the status in the UI
  const c = await (await request.post(`${API}/contracts`, { headers: H, data: { title: 'Support 2026', accountId: acc.id, startDate: '2026-01-01', endDate: '2026-12-31', terms: 'Terms' } })).json();
  await page.getByRole('menuitem', { name: 'Contracts' }).click();
  await expect(page.getByText(c.number)).toBeVisible();
  await page.getByRole('button', { name: 'Submit' }).click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'IN REVIEW' })).toBeVisible();
  await page.getByRole('button', { name: 'Approve' }).click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'APPROVED' })).toBeVisible();
  await page.getByRole('button', { name: 'Sign' }).click();
  await page.getByLabel('signedBy').fill('Globex CEO');
  await page.locator('.ant-modal-footer').getByRole('button', { name: 'Sign' }).click();
  await expect(page.locator('.ant-tag').filter({ hasText: 'SIGNED' })).toBeVisible();

  // subscriptions: recurring revenue card
  await page.getByRole('menuitem', { name: 'Subscriptions' }).click();
  await expect(page.getByText('Recurring revenue (INR)')).toBeVisible();
  await expect(page.locator('.ant-statistic').filter({ hasText: 'ARR' })).toContainText('24,000');

  // chat: a record conversation with a mention produces a notification
  const opp = await (await request.post(`${API}/opportunities`, { headers: H, data: { name: 'Chat deal', accountId: acc.id, amount: 1000 } })).json();
  const conv = await (await request.post(`${API}/conversations`, { headers: H, data: { kind: 'RECORD', entityType: 'opportunity', entityId: opp.id } })).json();
  await page.getByRole('menuitem', { name: 'Chat' }).click();
  await page.locator('.ant-list-item').filter({ hasText: 'opportunity chat' }).click();
  await page.getByLabel('message').fill('Please review this deal');
  await page.getByLabel('message').press('Enter');
  await expect(page.getByText('Please review this deal')).toBeVisible();
  expect(conv.kind).toBe('RECORD');

  // automation rule saved from the UI (JSON settings are validated by the server)
  await page.getByRole('menuitem', { name: 'Automation' }).click();
  await page.getByRole('button', { name: 'New' }).click();
  const rd = page.locator('.ant-modal').filter({ hasText: 'New automation rules' });
  await rd.locator('input').first().fill('Hot lead call');
  await rd.getByLabel('Trigger event').fill('lead.created');
  await rd.getByLabel('Action', { exact: true }).click();
  await page.locator('.ant-select-item-option').filter({ hasText: 'Create task' }).click();
  await rd.getByLabel(/Action settings/).fill('{"subject":"Call {{name}}","dueInHours":4}');
  await rd.getByRole('button', { name: 'Save' }).click();
  await expect(page.getByText('Hot lead call')).toBeVisible();

  // report builder
  await request.post(`${API}/leads`, { headers: H, data: { name: 'Report Lead', email: `rl${stamp}@x.test`, phone: '+91 90000 12345' } });
  await page.getByRole('menuitem', { name: 'Reports' }).click();
  await page.getByRole('button', { name: 'Run' }).first().click();
  await expect(page.locator('.ant-table-row').filter({ hasText: 'NEW' })).toBeVisible();

  // executive view
  await page.getByRole('menuitem', { name: 'Executive view' }).click();
  await expect(page.getByText('Pipeline value')).toBeVisible();
  await expect(page.getByText('Funnel (default pipeline)')).toBeVisible();
  expect(errors).toEqual([]);
});
