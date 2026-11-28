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
async function pick(page: Page, scope: ReturnType<Page['locator']>, label: string, option: string) {
  await scope.locator('.ant-form-item', { hasText: label }).first().locator('.ant-select').click();
  await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option', { hasText: option }).first().click();
}
function watch(page: Page) {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });
  return errors;
}

test('marketer builds a segment and a campaign, sends it with consent rules, captures a lead from a public form and sees the numbers', async ({ page, browser, request }) => {
  const errors = watch(page);
  const adminEmail = `m.admin.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Mark Co ${stamp}`, adminName: 'M Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  const invite = async (name: string, role: string) => {
    const email = `${name.toLowerCase()}.${stamp}@e2e.test`;
    const inv = await (await request.post(`${API}/users/invite`, { headers: H, data: { email, fullName: name, roleCodes: [role] } })).json();
    expect((await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } })).ok()).toBeTruthy();
    return email;
  };
  const marketer = await invite('Maya', 'MARKETING');
  const seller = await invite('Sam', 'SALES_EXEC');
  // two new leads: one gave consent, one did not
  await request.post(`${API}/leads`, { headers: H, data: { name: 'Ready Reader', email: 'ready@e2e.test', consentMarketing: true } });
  await request.post(`${API}/leads`, { headers: H, data: { name: 'Silent Sam', email: 'silent@e2e.test', consentMarketing: false } });

  await signIn(page, marketer);
  await page.getByRole('menuitem', { name: 'Marketing' }).click();
  await expect(page.getByRole('heading', { name: 'Marketing' })).toBeVisible();

  // --- segment with a live preview that separates people who can be e-mailed from those who cannot
  await page.getByRole('tab', { name: 'Segments' }).click();
  await page.getByRole('button', { name: /New/ }).click();
  const seg = page.locator('.ant-modal').filter({ hasText: 'New segment' });
  await seg.getByLabel('Name').fill('Fresh leads');
  await pick(page, seg, 'Lead status', 'New');
  await seg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await page.getByRole('row', { name: /Fresh leads/ }).getByRole('button', { name: 'Preview' }).click();
  const prev = page.locator('.ant-modal').filter({ hasText: 'Preview' });
  await expect(prev.locator('.ant-statistic').filter({ hasText: 'Can be e-mailed' }).locator('.ant-statistic-content-value')).toHaveText('1');
  await expect(prev.locator('.ant-statistic').filter({ hasText: 'Without consent' }).locator('.ant-statistic-content-value')).toHaveText('1');
  await prev.getByRole('button', { name: 'Close' }).click();

  // --- campaign using the starter template and the segment
  await page.getByRole('tab', { name: 'Campaigns' }).click();
  await page.getByRole('button', { name: /New/ }).click();
  const dlg = page.locator('.ant-modal').filter({ hasText: 'New campaigns' });
  await dlg.getByLabel('Name').fill('Spring launch');
  await pick(page, dlg, 'Channel', 'Email');
  await pick(page, dlg, 'E-mail template', 'Introduction');
  await pick(page, dlg, 'Segment', 'Fresh leads');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await page.getByRole('row', { name: /Spring launch/ }).click();

  const drawer = page.locator('.ant-drawer-content');
  await expect(drawer.getByText('DRAFT').first()).toBeVisible();
  await expect(drawer.getByText(/No e-mail provider is connected/)).toBeVisible();   // the screen is honest about delivery
  await drawer.getByRole('button', { name: 'Start campaign' }).click();
  await toast(page, 'Campaign started');
  await expect(drawer.getByText('ACTIVE').first()).toBeVisible();

  // --- members from the segment; consent is visible per person
  await drawer.getByRole('tab', { name: /Members/ }).click();
  await drawer.getByRole('button', { name: 'Add everyone in the segment' }).click();
  await toast(page, '2 added');
  await expect(drawer.getByRole('row', { name: /Ready Reader/ }).getByText('Consent', { exact: true })).toBeVisible();
  await expect(drawer.getByRole('row', { name: /Silent Sam/ }).getByText('No consent')).toBeVisible();

  // --- sending skips the person without consent and says nothing was delivered
  await drawer.getByRole('button', { name: 'Send now' }).click();
  await page.getByRole('button', { name: 'Send', exact: true }).click();
  await toast(page, /1 recorded as sent, 1 skipped.*nothing was delivered/);
  await expect(drawer.getByRole('row', { name: /Ready Reader/ }).getByText('SENT', { exact: true })).toBeVisible();
  await expect(drawer.getByRole('row', { name: /Silent Sam/ }).getByText('no consent', { exact: true })).toBeVisible();
  await drawer.getByRole('tab', { name: 'Activity' }).click();
  await expect(drawer.getByText('Recorded, not delivered')).toBeVisible();
  await expect(drawer.getByRole('row', { name: /Silent Sam/ }).getByText('NO_CONSENT', { exact: true })).toBeVisible();

  // --- cost
  await drawer.getByRole('tab', { name: 'Costs' }).click();
  await drawer.getByPlaceholder('Amount').fill('2500');
  await drawer.getByRole('button', { name: 'Add cost' }).click();
  await toast(page, 'Cost added');
  await expect(drawer.getByRole('row', { name: /2,500/ })).toBeVisible();
  await drawer.locator('.ant-drawer-close').click();

  // --- a web form for the campaign; its public link is used by an anonymous visitor
  await page.getByRole('tab', { name: 'Web forms' }).click();
  await page.getByRole('button', { name: /New/ }).click();
  const fdlg = page.locator('.ant-modal').filter({ hasText: 'New web forms' });
  await fdlg.getByLabel('Name', { exact: true }).fill('Spring landing');
  await pick(page, fdlg, 'Campaign', 'Spring launch');
  await fdlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await page.getByRole('row', { name: /Spring landing/ }).getByRole('button', { name: 'Link' }).click();
  const linkText = await page.locator('.ant-modal').locator('code').first().innerText();
  const url = linkText.trim();
  expect(url).toMatch(/\/f\/[0-9a-f]{20,}$/);
  await page.locator('.ant-modal').getByRole('button', { name: 'Close' }).first().click();

  const visitor = await (await browser.newContext()).newPage();
  const vErrors = watch(visitor);
  await visitor.goto(url);
  await expect(visitor.getByText('Spring landing')).toBeVisible();
  await visitor.getByLabel('Your name').fill('Web Visitor');
  await visitor.getByLabel('E-mail').fill('visitor@e2e.test');
  await visitor.getByRole('button', { name: 'Send' }).click();
  await expect(visitor.getByText('Please tick the box to agree to be contacted')).toBeVisible();   // consent is mandatory
  await visitor.getByRole('checkbox').check();
  await visitor.getByRole('button', { name: 'Send' }).click();
  await expect(visitor.getByText('Thank you').first()).toBeVisible();
  expect(vErrors, vErrors.join('\n')).toEqual([]);
  await visitor.goto(url.replace(/[0-9a-f]{20,}$/, 'ffffffffffffffffffffffff'));
  await expect(visitor.getByText('Form not found')).toBeVisible();
  await visitor.context().close();

  // --- the numbers now show the captured lead, the cost, and the lead carries its campaign
  await page.getByRole('tab', { name: 'Campaigns' }).click();
  await page.getByRole('row', { name: /Spring launch/ }).click();
  const d2 = page.locator('.ant-drawer-content');
  await expect(d2.locator('.ant-statistic').filter({ hasText: /^Leads/ }).locator('.ant-statistic-content-value')).toHaveText('1');
  await expect(d2.locator('.ant-statistic').filter({ hasText: /^Spent/ }).locator('.ant-statistic-content-value')).toContainText('2,500');
  await expect(d2.locator('.ant-statistic').filter({ hasText: /^Cost per lead/ }).locator('.ant-statistic-content-value')).toContainText('2,500');
  await d2.locator('.ant-drawer-close').click();
  await page.getByRole('menuitem', { name: 'Leads' }).click();
  await expect(page.getByRole('row', { name: /Web Visitor/ }).getByText('Spring launch')).toBeVisible();
  await signOut(page);

  // --- a sales executive has no marketing menu and cannot open the page
  await signIn(page, seller);
  await expect(page.getByRole('menuitem', { name: 'Marketing' })).toHaveCount(0);
  await page.goto('/campaigns');
  await expect(page.getByText('You do not have permission to open this page.')).toBeVisible();
  expect(errors, errors.join('\n')).toEqual([]);
});
