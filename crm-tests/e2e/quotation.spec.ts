import { test, expect, Page } from '@playwright/test';

const stamp = Date.now();
const PW = 'Passw0rd!234';
const API = 'http://localhost:8095/api/v1';

async function toast(page: Page, text: string | RegExp) {
  await expect(page.locator('.ant-message-notice').filter({ hasText: text }).first()).toBeVisible({ timeout: 10_000 });
}
async function signIn(page: Page, email: string) {
  await page.goto('/login');
  await page.locator('#login_email').fill(email);
  await page.locator('#login_password').fill(PW);
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.locator('.ant-layout-sider')).toBeVisible();
}
async function signOut(page: Page) {
  await page.locator('.ant-layout-header').getByText(/·/).click();
  await page.getByText('Sign out').click();
  await expect(page).toHaveURL(/\/login/);
}

test('seller quotes with a discount, the manager approves it in the inbox, the seller sends it and the customer accepts', async ({ page, request }) => {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });

  // --- set-up through the API: an organization with a seller and a manager, one opportunity and one product
  const adminEmail = `q.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Quote Co ${stamp}`, adminName: 'Q Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const invite = async (name: string, role: string) => {
    const email = `${name.toLowerCase()}.${stamp}@e2e.test`;
    const inv = await (await request.post(`${API}/users/invite`, { headers: H, data: { email, fullName: name, roleCodes: [role] } })).json();
    const acc = await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } });
    expect(acc.ok()).toBeTruthy();
    return { email, token: (await acc.json()).accessToken as string };
  };
  const seller = await invite('Seller', 'SALES_EXEC');
  const manager = await invite('Manager', 'SALES_MANAGER');
  await request.post(`${API}/products`, { headers: H, data: { sku: `WIDGET-${stamp}`, name: 'Steel widget', unitPrice: 1000, taxRate: 18 } });
  const account = await (await request.post(`${API}/accounts`, { headers: { Authorization: `Bearer ${seller.token}` }, data: { name: `Buyer ${stamp}` } })).json();
  const opp = await (await request.post(`${API}/opportunities`, { headers: { Authorization: `Bearer ${seller.token}` }, data: { name: `Widget deal ${stamp}`, accountId: account.id } })).json();
  expect(opp.id).toBeTruthy();

  // --- seller: new quotation with a 20 % discount
  await signIn(page, seller.email);
  await page.getByRole('menuitem', { name: 'Quotations' }).click();
  await page.getByRole('button', { name: /New quotation/ }).click();
  const dlg = page.locator('.ant-modal');
  await dlg.getByLabel('Title').fill('Widget supply');
  await dlg.locator('.ant-select').first().click();
  await page.locator('.ant-select-item-option', { hasText: new RegExp(`Widget deal ${stamp}`) }).click();
  await dlg.locator('.ant-select').nth(1).click();
  await page.locator('.ant-select-item-option', { hasText: /WIDGET/ }).click();
  await dlg.getByPlaceholder('Qty').fill('10');
  await dlg.getByPlaceholder('Disc').fill('20');
  await dlg.getByRole('button', { name: 'Save draft' }).click();
  await toast(page, /created/);

  // totals come from the server: 10 x 1000 = 10000, 20 % off = 2000, tax 18 % of 8000 = 1440, total 9440
  const drawer = page.locator('.ant-drawer-content');
  await expect(drawer.getByText('Total ₹9,440')).toBeVisible();
  await expect(drawer.getByText('Steel widget')).toBeVisible();
  await expect(drawer.getByText(/Will need approval: Sales manager/)).toBeVisible();

  // submit: the dialog names the approver, the quotation then becomes read-only
  await drawer.getByRole('button', { name: 'Submit', exact: true }).click();
  await expect(page.locator('.ant-modal-confirm').getByText(/Sales manager/)).toBeVisible();
  await page.locator('.ant-modal-confirm').getByRole('button', { name: 'Submit' }).click();
  await toast(page, 'Submitted');
  await expect(drawer.getByText('PENDING APPROVAL').first()).toBeVisible();
  await expect(drawer.getByRole('button', { name: 'Edit' })).toHaveCount(0);
  await expect(drawer.getByText('Step 1 · Sales manager')).toBeVisible();
  await drawer.getByRole('button', { name: 'Close' }).click();
  await signOut(page);

  // --- manager: inbox, reject with a reason is mandatory, then approve
  await signIn(page, manager.email);
  await page.getByRole('menuitem', { name: 'Approvals' }).click();
  const row = page.getByRole('row', { name: /Widget supply/ });
  await expect(row).toBeVisible();
  await row.getByRole('button', { name: 'Reject' }).click();
  await page.locator('.ant-modal').getByRole('button', { name: 'Reject' }).click();
  await expect(page.locator('.ant-modal').getByText('Please enter a value')).toBeVisible();
  await page.locator('.ant-modal').getByRole('button', { name: 'Cancel' }).click();
  await row.getByRole('button', { name: 'Approve' }).click();
  await toast(page, 'Approved');
  await expect(page.getByText('Nothing is waiting for you')).toBeVisible();
  await signOut(page);

  // --- seller: approved -> sent -> accepted; a follow-up task exists
  await signIn(page, seller.email);
  await page.getByRole('menuitem', { name: 'Quotations' }).click();
  await page.getByRole('row', { name: /Widget supply/ }).click();
  await expect(drawer.getByText('APPROVED').first()).toBeVisible();
  await expect(drawer.getByText(/Approved by Manager/)).toBeVisible();
  await drawer.getByRole('button', { name: 'Mark as sent' }).click();
  await toast(page, 'Marked as sent');
  await drawer.getByRole('button', { name: 'Accepted' }).click();
  await toast(page, 'Accepted');
  await expect(drawer.getByText('ACCEPTED').first()).toBeVisible();
  await drawer.getByRole('button', { name: 'Close' }).click();
  await signOut(page);

  expect(errors, errors.join('\n')).toEqual([]);
});

test('administrator edits approval rules and a user without the permission cannot', async ({ page, request }) => {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  const email = `r.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Rules Co ${stamp}`, adminName: 'R Admin', email, password: PW } })).json();
  const inv = await (await request.post(`${API}/users/invite`, { headers: { Authorization: `Bearer ${reg.accessToken}` }, data: { email: `agent.${stamp}@e2e.test`, fullName: 'Agent', roleCodes: ['SUPPORT_AGENT'] } })).json();
  await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } });

  await signIn(page, email);
  await page.getByRole('menuitem', { name: 'Settings' }).click();
  await page.getByRole('tab', { name: 'Quotation approvals' }).click();
  await expect(page.getByRole('row', { name: /Large quotation/ })).toBeVisible();
  await page.getByRole('button', { name: 'Add rule' }).click();
  const dlg = page.locator('.ant-modal');
  await dlg.getByLabel('Name').fill('Over fifty thousand');
  await dlg.getByLabel('Total at least').fill('50000');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await expect(dlg.getByText('Choose at least one role')).toBeVisible();
  await dlg.locator('.ant-select').click();
  await page.locator('.ant-select-item-option', { hasText: 'Sales manager' }).click();
  await dlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await expect(page.getByRole('row', { name: /Over fifty thousand/ })).toContainText('total ≥ ₹50,000');
  await expect(page.getByRole('row', { name: /Over fifty thousand/ })).toContainText('1. Sales manager');
  await signOut(page);

  // a support agent sees no quotation or product navigation and is refused the page
  await signIn(page, `agent.${stamp}@e2e.test`);
  await expect(page.getByRole('menuitem', { name: 'Quotations' })).toHaveCount(0);
  await expect(page.getByRole('menuitem', { name: 'Approvals' })).toHaveCount(0);
  await page.goto('/quotations');
  await expect(page.getByText('You do not have permission to open this page.')).toBeVisible();
  expect(errors, errors.join('\n')).toEqual([]);
});
