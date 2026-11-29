import { test, expect, Page } from '@playwright/test';

const stamp = Date.now();
const email = `ui.admin.${stamp}@e2e.test`;
const company = `Kumar Steel ${stamp}`;
const PW = 'Passw0rd!234';

async function toast(page: Page, text: string | RegExp) {
  await expect(page.locator('.ant-message-notice').filter({ hasText: text }).first()).toBeVisible({ timeout: 10_000 });
}

test('register, capture a lead, qualify, convert, work the deal on the board, see it on the dashboard', async ({ page }) => {
  const errors: string[] = [];
  page.on('pageerror', (e) => errors.push(e.message));
  page.on('console', (m) => { if (m.type() === 'error' && !/favicon|Failed to load resource/.test(m.text())) errors.push(m.text()); });

  // --- create the organization from the sign-in page
  await page.goto('/');
  await expect(page).toHaveURL(/\/login/);
  await page.getByRole('tab', { name: 'Create organization' }).click();
  await page.locator('#register_organizationName').fill(`E2E Traders ${stamp}`);
  await page.locator('#register_adminName').fill('Asha Admin');
  await page.locator('#register_email').fill(email);
  await page.locator('#register_password').fill(PW);
  await page.getByRole('button', { name: 'Create organization' }).click();
  await expect(page.getByRole('heading', { name: 'Sales dashboard' })).toBeVisible();

  // --- new lead through the form
  await page.getByRole('menuitem', { name: 'Leads' }).click();
  await page.getByRole('button', { name: /New/ }).click();
  const dlg = page.locator('.ant-modal');
  await dlg.getByLabel('Name', { exact: true }).fill('Ravi Kumar');
  await dlg.getByLabel('Company').fill(company);
  await dlg.getByLabel('E-mail').fill(`ravi.${stamp}@kumar.test`);
  await dlg.getByLabel('Phone').fill('+91 98765 43210');
  await dlg.getByLabel('Estimated value').fill('250000');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await expect(page.getByRole('row', { name: new RegExp(company) })).toBeVisible();

  // --- server-side validation is shown on the field
  await page.getByRole('button', { name: /New/ }).click();
  await dlg.getByLabel('Name', { exact: true }).fill('Bad Email');
  await dlg.getByLabel('E-mail').fill('not-an-email');
  await dlg.getByRole('button', { name: 'Save' }).click();
  await expect(dlg.getByText('must be a valid e-mail address')).toBeVisible();
  await dlg.getByRole('button', { name: 'Cancel' }).click();

  // --- qualify and convert in the lead drawer
  await page.getByRole('row', { name: new RegExp(company) }).click();
  const drawer = page.locator('.ant-drawer-content');
  await expect(drawer.getByText('Ravi Kumar').first()).toBeVisible();
  await drawer.getByRole('button', { name: 'Qualify', exact: true }).click();
  await toast(page, 'Lead qualified');
  await drawer.getByRole('button', { name: 'Convert', exact: true }).click();
  await page.locator('.ant-modal').getByRole('button', { name: 'Convert', exact: true }).click();
  await toast(page, 'Lead converted');

  // --- the new account and the board
  await page.getByRole('menuitem', { name: 'Accounts' }).click();
  await expect(page.getByRole('row', { name: new RegExp(company) })).toBeVisible();
  await page.getByRole('menuitem', { name: 'Opportunities' }).click();
  const card = page.locator('.kanban-card', { hasText: company });
  await expect(card).toBeVisible();

  // drag the card to Proposal: the stage rule needs an expected close date, so the UI must surface the server message
  await card.dragTo(page.locator('.kanban-col', { hasText: 'Proposal' }));
  await expect(page.locator('.ant-message-notice').filter({ hasText: /expectedCloseDate/ }).first()).toBeVisible({ timeout: 10_000 });

  // give it a close date in the table view, then move again
  await page.getByText('Table', { exact: true }).click();
  await page.getByRole('row', { name: new RegExp(company) }).getByRole('button').first().click();
  const edit = page.locator('.ant-modal');
  await edit.getByLabel('Expected close').fill('2027-03-31');
  await edit.getByLabel('Expected close').press('Enter');
  await edit.getByRole('button', { name: 'Save' }).click();
  await toast(page, 'Saved');
  await page.getByText('Board', { exact: true }).click();
  await page.locator('.kanban-card', { hasText: company }).dragTo(page.locator('.kanban-col', { hasText: 'Proposal' }));
  await toast(page, 'Moved to Proposal');
  await expect(page.locator('.kanban-col', { hasText: 'Proposal' }).locator('.kanban-card', { hasText: company })).toBeVisible();

  // --- dashboard reflects the open deal, global search finds the account
  await page.getByRole('menuitem', { name: 'Dashboard', exact: true }).click();
  await expect(page.getByText('Open pipeline')).toBeVisible();
  await expect(page.getByText('₹2,50,000').first()).toBeVisible();
  await page.locator('.ant-layout-header').getByRole('combobox').click();
  await page.keyboard.type('Kumar Steel');
  await expect(page.locator('.ant-select-item-option', { hasText: company }).first()).toBeVisible({ timeout: 10_000 });

  // --- the auto-created follow-up task exists (outbox -> assignment workflow)
  await page.getByRole('menuitem', { name: 'Tasks' }).click();
  await expect(page.getByText('Follow up with Ravi Kumar')).toBeVisible({ timeout: 15_000 });

  // --- admin screens
  await page.getByRole('menuitem', { name: 'Users & roles' }).click();
  await expect(page.getByRole('row', { name: /Asha Admin/ })).toBeVisible();
  await page.getByRole('menuitem', { name: 'Audit trail' }).click();
  await expect(page.getByText('lead.converted').first()).toBeVisible();
  await page.getByRole('menuitem', { name: 'Settings' }).click();
  await expect(page.getByText('Business rules')).toBeVisible();

  // --- sign out
  await page.getByText('Asha Admin').first().click();
  await page.getByText('Sign out').click();
  await expect(page).toHaveURL(/\/login/);
  expect(errors, errors.join('\n')).toEqual([]);
});

test('a user without permissions cannot open admin pages', async ({ page, request }) => {
  const api = 'http://localhost:5173/api/v1';
  const reg = await request.post(`${api}/auth/register-tenant`, { data: { organizationName: `Perm Co ${stamp}`, adminName: 'Boss', email: `boss.${stamp}@e2e.test`, password: PW } });
  const admin = (await reg.json()).accessToken;
  const inv = await request.post(`${api}/users/invite`, { headers: { Authorization: `Bearer ${admin}` }, data: { email: `agent.${stamp}@e2e.test`, fullName: 'Sam Agent', roleCodes: ['SUPPORT_AGENT'] } });
  const token = (await inv.json()).inviteToken;
  await page.goto('/login');
  await page.getByRole('tab', { name: 'Accept invitation' }).click();
  await page.locator('#invite_token').fill(token);
  await page.locator('#invite_password').fill(PW);
  await page.getByRole('button', { name: 'Join' }).click();
  await expect(page.getByRole('menuitem', { name: 'Accounts' })).toBeVisible();
  await expect(page.getByRole('menuitem', { name: 'Leads' })).toHaveCount(0);
  await expect(page.getByRole('menuitem', { name: 'Users & roles' })).toHaveCount(0);
  await page.goto('/users');
  await expect(page.getByText('You do not have permission to open this page.')).toBeVisible();
});
