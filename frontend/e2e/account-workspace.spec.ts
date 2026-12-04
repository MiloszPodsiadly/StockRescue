import { expect, test } from '@playwright/test'

test('account chooser shows honest no-membership setup and keeps account reference copyable', async ({ page, context }) => {
  const account = { id: '7d1ca6d4-dcd4-42af-bef8-0f4805c11ec4', email: 'operator@example.test', createdAt: '2026-10-30T00:00:00Z' }
  await page.route('**/api/v1/auth/me', route => route.fulfill({ status: 200, json: account }))
  await page.route('**/api/v1/auth/active-organization', route => route.fulfill({ status: 204 }))
  await page.route(url => url.pathname === '/api/v1/organizations', route => route.fulfill({
    status: 200,
    json: { items: [], offset: 0, limit: 25, hasMore: false },
  }))
  await context.grantPermissions(['clipboard-read', 'clipboard-write'])

  await page.setViewportSize({ width: 1440, height: 1100 })
  await page.goto('/account')
  await expect(page.getByRole('heading', { name: 'Choose where to work.' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'No organization access yet.' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Create your first organization.' })).toBeVisible()
  await expect(page.getByRole('list', { name: 'Workspace setup progress' }).getByText('Signed in')).toBeVisible()
  await expect(page.getByRole('navigation', { name: 'Workspace navigation' }).getByRole('link', { name: 'Account and organizations' })).toHaveAttribute('aria-current', 'page')
  await expect(page.getByRole('navigation', { name: 'Breadcrumb' }).getByText('Account and organizations')).toHaveAttribute('aria-current', 'page')

  const reference = page.locator('[data-account-reference]')
  await expect(reference).toHaveText(account.id)
  await page.getByRole('button', { name: 'Copy reference' }).click()
  await expect(page.getByRole('status')).toContainText('Account reference copied.')
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(account.id)
  await page.screenshot({ path: '../.tools/screenshots/sr007-p11-account-desktop.png', fullPage: true })

  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  const menuToggle = page.getByRole('button', { name: 'Open workspace navigation' })
  await menuToggle.click()
  await expect(page.getByRole('navigation', { name: 'Mobile workspace navigation' }).getByRole('link', { name: 'Account and organizations' })).toBeVisible()
  await page.screenshot({ path: '../.tools/screenshots/sr007-p12-account-mobile-navigation.png', fullPage: true })
  await page.keyboard.press('Escape')
  await expect(menuToggle).toHaveAttribute('aria-expanded', 'false')
  await expect(menuToggle).toBeFocused()
  await page.screenshot({ path: '../.tools/screenshots/sr007-p11-account-mobile.png', fullPage: true })
})
