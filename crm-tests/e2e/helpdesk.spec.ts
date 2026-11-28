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
/** Open the antd select inside the form item with this label and choose an option (scoped to the open dropdown). */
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
async function setup(request: any, label: string) {
  const adminEmail = `h.admin.${label}.${stamp}@e2e.test`;
  const reg = await (await request.post(`${API}/auth/register-tenant`, { data: { organizationName: `Help Co ${label} ${stamp}`, adminName: 'H Admin', email: adminEmail, password: PW } })).json();
  const H = { Authorization: `Bearer ${reg.accessToken}` };
  // leave new tickets unassigned so the journey is deterministic (auto-assignment is covered by the backend tests)
  await request.put(`${API}/settings`, { headers: H, data: { 'support.assignment.mode': 'MANUAL' } });
  const invite = async (name: string, role: string) => {
    const email = `${name.toLowerCase()}.${label}.${stamp}@e2e.test`;
    const inv = await (await request.post(`${API}/users/invite`, { headers: H, data: { email, fullName: name, roleCodes: [role] } })).json();
    expect((await request.post(`${API}/auth/accept-invite`, { data: { token: inv.inviteToken, password: PW } })).ok()).toBeTruthy();
    return email;
  };
  return { H, agent: await invite('Agent', 'SUPPORT_AGENT'), manager: await invite('Boss', 'SUPPORT_MANAGER') };
}

test('agent raises, takes, replies, pauses, resolves and closes a ticket; the SLA clock and history show it', async ({ page, request }) => {
  const errors = watch(page);
  const { agent } = await setup(request, 'a');
  await signIn(page, agent);
  await page.getByRole('menuitem', { name: 'Support tickets' }).click();
  await expect(page.getByRole('heading', { name: 'Support tickets' })).toBeVisible();

  // --- raise an urgent ticket
  await page.getByRole('button', { name: /New ticket/ }).click();
  const dlg = page.locator('.ant-modal');
  await dlg.getByLabel('Subject').fill('Router keeps rebooting');
  await pick(page, dlg, 'Priority', 'Urgent');
  await expect(dlg.locator('.ant-form-item', { hasText: 'Priority' }).locator('.ant-select-selection-item')).toHaveText('Urgent');
  await dlg.getByRole('button', { name: 'Create ticket' }).click();
  await toast(page, /tell us who raised it/);                                    // server-side rule shown to the user
  await dlg.getByLabel('Requester name (if not a contact)').fill('Meera Shah');
  await dlg.getByRole('button', { name: 'Create ticket' }).click();
  await toast(page, /created/);

  const drawer = page.locator('.ant-drawer-content');
  await expect(drawer.getByText('Router keeps rebooting').first()).toBeVisible();
  await expect(drawer.getByText('NEW').first()).toBeVisible();
  await expect(drawer.getByText(/On track/).first()).toBeVisible();            // response and resolution targets applied
  await expect(drawer.getByText('Unassigned').first()).toBeVisible();

  // --- take it, leave an internal note, then reply to the customer
  await drawer.getByRole('button', { name: 'Take it' }).click();
  await toast(page, 'Assigned to you');
  await expect(drawer.getByText('OPEN').first()).toBeVisible();
  const box = drawer.getByPlaceholder(/Reply to the customer/);
  const send = async (text: string, internal: boolean) => {
    await box.fill(text);
    if (internal) await drawer.getByRole('checkbox', { name: 'Internal note' }).check();
    await expect(box).toHaveValue(text);
    const done = page.waitForResponse((r) => r.url().includes('/comments') && r.request().method() === 'POST');
    await drawer.getByRole('button', { name: 'Send', exact: true }).click();
    expect((await done).status()).toBe(200);
    await expect(box).toHaveValue('');                                           // the composer is cleared once the message is saved
  };
  await send('Check the PSU before replying', true);
  await expect(drawer.getByText('Check the PSU before replying')).toBeVisible();
  await expect(drawer.getByText('Internal note', { exact: true })).toHaveCount(2);   // the tag and the checkbox label
  await send('We are looking into it now.', false);
  await expect(drawer.getByText('We are looking into it now.')).toBeVisible();
  await expect(drawer.getByText(/replied /)).toBeVisible();                     // first-response time recorded

  // --- waiting for the customer pauses the clock and needs a reason
  await drawer.getByRole('button', { name: 'Pending customer' }).click();
  const prompt = page.locator('.ant-modal').filter({ hasText: 'Waiting for the customer' });
  await prompt.getByRole('button', { name: 'Pause clock' }).click();
  await expect(prompt.getByText('Please enter a value')).toBeVisible();
  await prompt.getByRole('textbox').fill('Asked for the router serial number');
  await prompt.getByRole('button', { name: 'Pause clock' }).click();
  await toast(page, 'Waiting for customer');
  await expect(drawer.getByText('PENDING CUSTOMER').first()).toBeVisible();
  await expect(drawer.getByText('Paused').first()).toBeVisible();
  await drawer.getByRole('button', { name: 'Resume' }).click();
  await toast(page, 'Back to open');

  // --- resolve, record feedback, close
  await drawer.getByRole('button', { name: 'Resolve', exact: true }).click();
  const res = page.locator('.ant-modal').filter({ hasText: 'Resolve ticket' });
  await res.getByRole('textbox').first().fill('Replaced the faulty power supply');
  await res.getByRole('button', { name: 'Resolve', exact: true }).click();
  await toast(page, 'Resolved');
  await expect(drawer.getByText('RESOLVED').first()).toBeVisible();
  await expect(drawer.getByText('Replaced the faulty power supply')).toBeVisible();
  await expect(drawer.getByText('Met', { exact: false }).first()).toBeVisible();
  await drawer.getByRole('button', { name: 'Record feedback' }).click();
  await page.locator('.ant-modal .ant-rate-star-second').nth(3).click();
  await page.locator('.ant-modal').getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Feedback recorded');
  await expect(drawer.getByText('Customer feedback')).toBeVisible();
  await drawer.locator('.ant-drawer-extra').getByRole('button', { name: 'Close', exact: true }).click();
  await toast(page, 'Closed');
  await expect(drawer.getByText('CLOSED').first()).toBeVisible();
  await expect(drawer.getByPlaceholder(/Reply to the customer/)).toHaveCount(0);   // a closed ticket takes no more messages

  // --- the history tab tells the whole story, including the pause reason
  await drawer.getByRole('tab', { name: 'History' }).click();
  await expect(drawer.getByText('SLA paused')).toBeVisible();
  await expect(drawer.getByText('Asked for the router serial number').first()).toBeVisible();
  await drawer.locator('.ant-drawer-close').click();
  await expect(page.getByRole('row', { name: /Router keeps rebooting/ })).toHaveCount(0);   // closed tickets leave the "Open" view
  await page.getByText('All', { exact: true }).click();
  await expect(page.getByRole('row', { name: /Router keeps rebooting/ })).toBeVisible();
  await signOut(page);
  expect(errors, errors.join('\n')).toEqual([]);
});

test('manager sees the support numbers and configures hours; an agent cannot change the configuration', async ({ page, request }) => {
  const errors = watch(page);
  const { H, agent, manager } = await setup(request, 'm');
  // one unassigned ticket so the dashboard has something to show
  await request.post(`${API}/tickets`, { headers: H, data: { subject: 'Invoice question', requesterName: 'Ravi', priority: 'HIGH' } });

  await signIn(page, manager);
  await page.getByRole('menuitem', { name: 'Support tickets' }).click();
  await expect(page.locator('.ant-statistic').filter({ hasText: 'Unassigned' }).locator('.ant-statistic-content-value')).toHaveText('1');
  await page.getByText('Unassigned', { exact: true }).first().click();
  await expect(page.getByRole('row', { name: /Invoice question/ })).toBeVisible();

  await page.getByRole('menuitem', { name: 'Settings' }).click();
  await page.getByRole('tab', { name: 'Helpdesk' }).click();
  await expect(page.getByText('Support hours and rules')).toBeVisible();
  await expect(page.getByRole('row', { name: /Urgent/ })).toBeVisible();        // default SLA policies are there
  // a manager may edit SLA policies and queues but only the administrator saves hours
  await expect(page.getByRole('button', { name: 'Save' })).toHaveCount(0);
  await page.getByRole('row', { name: /High/ }).getByRole('button').first().click();
  const dlg = page.locator('.ant-modal');
  await dlg.getByLabel('First response within (minutes)').fill('30');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await expect(page.getByRole('row', { name: /High/ })).toContainText('30');
  await signOut(page);

  // administrator saves new hours; a bad time is refused on the field
  await signIn(page, `h.admin.m.${stamp}@e2e.test`);
  await page.getByRole('menuitem', { name: 'Settings' }).click();
  await page.getByRole('tab', { name: 'Helpdesk' }).click();
  await page.locator('#support_hours_start').fill('9am');
  await page.getByRole('button', { name: 'Save' }).click();
  await expect(page.getByText('Use HH:MM, e.g. 09:00')).toBeVisible();
  await page.locator('#support_hours_start').fill('08:30');
  await page.getByRole('checkbox', { name: 'Sat' }).check();
  await page.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Support settings saved');
  await signOut(page);

  // the agent has no edit buttons on configuration
  await signIn(page, agent);
  await page.getByRole('menuitem', { name: 'Settings' }).click();
  await page.getByRole('tab', { name: 'Helpdesk' }).click();
  await expect(page.getByRole('row', { name: /Urgent/ })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Save' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: /New/ })).toHaveCount(0);
  expect(errors, errors.join('\n')).toEqual([]);
});
