import { expect, test } from '@playwright/test'

const account = { id: 'actor-1', email: 'operator@example.test', createdAt: '2026-10-30T00:00:00Z' }
const organizations = [
  { id: 'org-a', name: 'Cooperative A', membershipId: 'member-a', role: 'MEMBER', createdAt: account.createdAt },
  { id: 'org-b', name: 'Cooperative B', membershipId: 'member-b', role: 'ORG_ADMIN', createdAt: account.createdAt },
]

test('workspace shell follows selected organization, server permissions and store scope', async ({ page }) => {
  let activeOrganization = organizations[0]!
  await page.route('**/api/v1/auth/me', route => route.fulfill({ status: 200, json: account }))
  await page.route('**/api/v1/auth/csrf', route => route.fulfill({ status: 200, json: { token: 'test-csrf-token' } }))
  await page.route('**/api/v1/auth/active-organization', async route => {
    if (route.request().method() === 'GET') return route.fulfill({ status: 200, json: activeOrganization })
    const body = route.request().postDataJSON() as { organizationId: string }
    const selected = organizations.find(organization => organization.id === body.organizationId)
    if (!selected) return route.fulfill({ status: 404 })
    activeOrganization = selected
    return route.fulfill({ status: 200, json: selected })
  })
  await page.route(url => url.pathname === '/api/v1/organizations', route => route.fulfill({
    status: 200, json: { items: organizations, offset: 0, limit: 25, hasMore: false },
  }))
  await page.route(url => /^\/api\/v1\/organizations\/org-[ab]$/.test(url.pathname), route => {
    const pathname = new URL(route.request().url()).pathname
    const organization = organizations.find(item => pathname.endsWith(item.id))!
    return route.fulfill({ status: 200, json: organization })
  })
  await page.route('**/api/v1/auth/me/effective-permissions', route => {
    const isAdmin = activeOrganization.role === 'ORG_ADMIN'
    return route.fulfill({ status: 200, json: {
      organization: activeOrganization,
      organizationActions: isAdmin ? ['READ_ORGANIZATION', 'MANAGE_ACCESS', 'MANAGE_TRANSPORT_LANES', 'MANAGE_DATA_IMPORTS'] : ['READ_ORGANIZATION'],
      allStoreActions: isAdmin ? ['READ_STORE'] : [],
      storeGrants: [],
    } })
  })
  await page.route(url => /^\/api\/v1\/organizations\/org-[ab]\/stores$/.test(url.pathname), route => route.fulfill({
    status: 200, json: { canCreate: false, canRegisterCandidateLots: false, hasMore: false, items: [] },
  }))

  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('/organizations/org-a/stores')
  await expect(page.getByRole('heading', { name: 'Cooperative A' })).toBeVisible()
  await expect(page.getByLabel('Organization', { exact: true })).toHaveValue('org-a')
  const memberNavigation = page.getByRole('navigation', { name: 'Workspace navigation' })
  await expect(memberNavigation.getByRole('link', { name: 'Historical transfers' })).toHaveCount(0)
  await expect(memberNavigation.getByRole('link', { name: 'Data imports' })).toHaveCount(0)
  await expect(memberNavigation.getByRole('link', { name: 'Inventory' })).toHaveCount(0)
  await expect(page.getByRole('navigation', { name: 'Breadcrumb' }).getByText('Stores')).toHaveAttribute('aria-current', 'page')
  await page.screenshot({ path: '../.tools/screenshots/sr007-p12-workspace-desktop.png', fullPage: true })

  await page.getByLabel('Organization', { exact: true }).selectOption('org-b')
  await expect(page).toHaveURL(/\/organizations\/org-b$/)
  await expect(page.getByRole('region', { name: 'Organization context' }).getByLabel('Organization', { exact: true })).toHaveValue('org-b')
  await expect(page.getByRole('heading', { name: 'Operations overview' })).toBeVisible()
  const adminNavigation = page.getByRole('navigation', { name: 'Workspace navigation' })
  await expect(adminNavigation.getByRole('link', { name: 'Historical transfers' })).toBeVisible()
  await expect(adminNavigation.getByRole('link', { name: 'Transport lanes' })).toBeVisible()
  await expect(adminNavigation.getByRole('link', { name: 'Members and access' })).toBeVisible()
  await expect(adminNavigation.getByRole('link', { name: 'Data imports' })).toBeVisible()
  await expect(adminNavigation.getByRole('link', { name: 'Inventory' })).toHaveCount(0)
  await expect(page.getByLabel('Organization', { exact: true })).toHaveValue('org-b')

  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.getByRole('button', { name: 'Open workspace navigation' }).click()
  await expect(page.getByRole('navigation', { name: 'Mobile workspace navigation' }).getByRole('link', { name: 'Members and access' })).toBeVisible()
  await page.screenshot({ path: '../.tools/screenshots/sr007-p12-workspace-mobile.png', fullPage: true })

  await page.keyboard.press('Escape')
  const mobileToggle = page.getByRole('button', { name: 'Open workspace navigation' })
  await expect(mobileToggle).toBeFocused()
  for (const width of [320, 375, 390, 768, 1024, 1440, 1920]) {
    await page.setViewportSize({ width, height: width <= 390 ? 844 : 1000 })
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `workspace overflows at ${width}px`).toBe(true)
    await expect(page.getByRole('main')).toBeVisible()
    if (width <= 1023) {
      await expect(mobileToggle).toBeVisible()
      await mobileToggle.click()
      await expect(page.getByRole('navigation', { name: 'Mobile workspace navigation' })).toBeVisible()
      await page.keyboard.press('Escape')
      await expect(mobileToggle).toBeFocused()
    } else {
      await expect(mobileToggle).toBeHidden()
      await expect(page.getByRole('navigation', { name: 'Workspace navigation' })).toBeVisible()
    }
  }

  await page.setViewportSize({ width: 844, height: 390 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.emulateMedia({ forcedColors: 'active' })
  await page.keyboard.press('Tab')
  const focusOutline = await page.evaluate(() => getComputedStyle(document.activeElement!).outlineStyle)
  expect(focusOutline).not.toBe('none')
})
