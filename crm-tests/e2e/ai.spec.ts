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
function watch(page: Page) {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  return errors;
}

test('AI assistant: off by default, admin turns it on, knowledge is approved before it answers, record help is advice only, usage is logged', async ({ page, request }) => {
  const errors = watch(page);
  const adminEmail = `ai.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `AI Co ${stamp}`, adminName: 'A Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const invite = async (name: string, role: string) => {
    const email = `${name.toLowerCase()}.${stamp}@e2e.test`;
    const inv = await (await request.post(`${API}/users/invite`, { headers: H, data: { email, fullName: name, roleCodes: [role] } })).json();
    expect((await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } })).ok()).toBeTruthy();
    return email;
  };
  const boss = await invite('Bobby', 'SUPPORT_MANAGER');
  const seller = await invite('Sammy', 'SALES_EXEC');
  const sellerTok = (await (await request.post(`${API}/auth/login`, { data: { email: seller, password: PW } })).json()).accessToken;
  const lead = await (await request.post(`${API}/leads`, { headers: { Authorization: `Bearer ${sellerTok}` }, data: { name: 'Dana Prospect', company: 'Acme Works', email: 'dana@acme.test', phone: '+91 98765 43210', requirements: 'Needs a CRM for a team of twelve people' } })).json();
  expect(lead.id).toBeTruthy();

  // --- the assistant is off until an administrator switches it on
  await signIn(page, seller);
  await page.getByRole('menuitem', { name: 'Leads' }).click();
  await page.getByRole('row', { name: /Dana Prospect/ }).click();
  let drawer = page.locator('.ant-drawer-content');
  await drawer.getByRole('tab', { name: 'AI assistant' }).click();
  await expect(drawer.getByText('AI assistance is turned off for your organisation')).toBeVisible();
  await drawer.locator('.ant-drawer-close').click();
  await signOut(page);

  await signIn(page, adminEmail);
  await page.getByRole('menuitem', { name: 'AI assistant' }).click();
  await page.getByRole('tab', { name: 'Settings and usage' }).click();
  await expect(page.getByText('No', { exact: true }).first()).toBeVisible();      // no language model connected: stated plainly
  await page.getByRole('switch', { name: 'Enable AI assistance' }).click();
  await toast(page, 'AI assistance turned on');
  await expect(page.getByText('Questions, prompts and answers are not stored in this log.')).toBeVisible();
  await signOut(page);

  // --- the support manager writes an article; a draft is never used until it is approved
  await signIn(page, boss);
  await page.getByRole('menuitem', { name: 'AI assistant' }).click();
  await page.getByRole('tab', { name: 'Knowledge' }).click();
  await page.getByRole('button', { name: /New/ }).click();
  const dlg = page.locator('.ant-modal').filter({ hasText: 'New knowledge articles' });
  await dlg.getByLabel('Title').fill('Refund policy');
  await dlg.getByLabel('Article text').fill('Customers may return hardware within 30 days of delivery for a full refund.\n\nSoftware licences are refundable within 14 days if unused.');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await expect(page.getByRole('row', { name: /Refund policy/ }).getByText('DRAFT')).toBeVisible();

  const ask = async (q: string) => {
    await page.getByRole('tab', { name: 'Ask' }).click();
    await page.getByPlaceholder(/Ask a question/).fill(q);
    await page.getByPlaceholder(/Ask a question/).press('Enter');
  };
  await ask('How long do customers have to return hardware for a refund?');
  await expect(page.getByText('I could not find this in the approved knowledge articles')).toBeVisible();
  await page.getByRole('tab', { name: 'Knowledge' }).click();
  await page.getByRole('row', { name: /Refund policy/ }).getByRole('button', { name: 'Approve' }).click();
  await page.getByRole('button', { name: 'Approve', exact: true }).last().click();
  await toast(page, 'Article approved');
  await expect(page.getByRole('row', { name: /Refund policy/ }).getByText('APPROVED')).toBeVisible();
  await ask('How long do customers have to return hardware for a refund?');
  const card = page.locator('.ant-card').filter({ hasText: 'Sources' });
  await expect(card.getByText('within 30 days of delivery').first()).toBeVisible();
  await expect(card.getByText('Rule-based, no language model')).toBeVisible();
  await signOut(page);

  // --- a seller gets a summary, next steps, a draft and an explained score; nothing is changed
  await signIn(page, seller);
  await page.getByRole('menuitem', { name: 'Leads' }).click();
  await page.getByRole('row', { name: /Dana Prospect/ }).click();
  drawer = page.locator('.ant-drawer-content');
  await drawer.getByRole('tab', { name: 'AI assistant' }).click();
  await expect(drawer.getByText('No language model is connected')).toBeVisible();
  await drawer.getByRole('button', { name: 'Summarise' }).click();
  await expect(drawer.getByText('Lead Dana Prospect')).toBeVisible();
  await expect(drawer.getByText(/Company: Acme Works/)).toBeVisible();
  await expect(drawer.getByText('dana@acme.test')).toHaveCount(1);      // shown in the Details tab only, never in the generated summary
  await drawer.getByRole('button', { name: 'Suggest next steps' }).click();
  await expect(drawer.getByText('Make first contact')).toBeVisible();
  await expect(drawer.getByText('Nothing has been created or changed.')).toBeVisible();
  await drawer.getByRole('button', { name: 'Draft an e-mail' }).click();
  await expect(drawer.getByText('Not sent. Review and edit before using it.')).toBeVisible();
  await expect(drawer.getByText(/Why this lead scores/)).toBeVisible();
  await expect(drawer.getByText('E-mail address given')).toBeVisible();
  await drawer.locator('.ant-drawer-close').click();
  // a seller sees neither the scoring evaluation nor the settings
  await page.getByRole('menuitem', { name: 'AI assistant' }).click();
  await expect(page.getByRole('tab', { name: 'Settings and usage' })).toHaveCount(0);
  await expect(page.getByRole('tab', { name: 'Lead scoring' })).toHaveCount(0);
  await signOut(page);

  // --- the administrator sees the usage log (without content) and the honest scoring verdict
  await signIn(page, adminEmail);
  await page.getByRole('menuitem', { name: 'AI assistant' }).click();
  await page.getByRole('tab', { name: 'Lead scoring' }).click();
  await expect(page.getByText('Not enough outcomes to judge the score yet')).toBeVisible();
  await page.getByRole('tab', { name: 'Settings and usage' }).click();
  await expect(page.getByRole('row', { name: /Sammy/ }).first()).toBeVisible();
  await expect(page.getByText('dana@acme.test')).toHaveCount(0);
  expect(errors, errors.join('\n')).toEqual([]);
});
