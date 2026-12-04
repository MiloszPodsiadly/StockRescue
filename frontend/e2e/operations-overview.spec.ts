import { expect, test } from '@playwright/test'

const account = { id: 'actor-1', email: 'operator@example.test', createdAt: '2026-10-30T00:00:00Z' }
const organizations = [
  { id: 'org-a', name: 'Northside Cooperative', membershipId: 'member-a', role: 'ORG_ADMIN', createdAt: account.createdAt },
  { id: 'org-b', name: 'Riverside Cooperative', membershipId: 'member-b', role: 'MEMBER', createdAt: account.createdAt },
]

function store(id: string, name: string) {
  return {
    id, code: id.toUpperCase(), name, zoneId: 'Europe/Warsaw', active: true, version: 1,
    addressLine1: null, city: 'Warsaw', postalCode: null, countryCode: 'PL', importOnboarding: true,
    physicalConfigurationRequired: true,
    allowedActions: ['READ_STORE', 'READ_INVENTORY', 'MANAGE_STORAGE_ZONES'],
    createdAt: '2026-10-30T00:00:00Z', updatedAt: '2026-10-30T00:00:00Z',
  }
}

async function installWorkspaceMocks(page: import('@playwright/test').Page) {
  let activeOrganization = organizations[0]!
  const storeReads: Array<{ organizationId: string, state: string | null, limit: string | null }> = []
  await page.route('**/api/v1/auth/me', route => route.fulfill({ status: 200, json: account }))
  await page.route('**/api/v1/auth/csrf', route => route.fulfill({ status: 200, json: { token: 'test-csrf-token' } }))
  await page.route('**/api/v1/auth/active-organization', async route => {
    if (route.request().method() === 'GET') return route.fulfill({ status: 200, json: activeOrganization })
    const body = route.request().postDataJSON() as { organizationId: string }
    const selected = organizations.find(item => item.id === body.organizationId)
    if (!selected) return route.fulfill({ status: 404 })
    activeOrganization = selected
    return route.fulfill({ status: 200, json: selected })
  })
  await page.route(url => url.pathname === '/api/v1/organizations', route => route.fulfill({
    status: 200, json: { items: organizations, offset: 0, limit: 25, hasMore: false },
  }))
  await page.route(url => /^\/api\/v1\/organizations\/org-[ab]$/.test(url.pathname), route => {
    const organization = organizations.find(item => route.request().url().endsWith(item.id))!
    return route.fulfill({ status: 200, json: organization })
  })
  await page.route('**/api/v1/auth/me/effective-permissions', route => {
    const isAdmin = activeOrganization.id === 'org-a'
    return route.fulfill({ status: 200, json: {
      organization: activeOrganization,
      organizationActions: isAdmin
        ? ['READ_ORGANIZATION', 'CREATE_STORE', 'READ_CATALOG', 'MANAGE_DATA_IMPORTS', 'MANAGE_ACCESS', 'MANAGE_TRANSPORT_LANES']
        : ['READ_ORGANIZATION', 'READ_CATALOG'],
      allStoreActions: isAdmin ? ['READ_STORE', 'READ_TRANSFERS'] : [],
      storeGrants: [],
    } })
  })
  await page.route(url => /^\/api\/v1\/organizations\/org-[ab]\/stores$/.test(url.pathname), route => {
    const url = new URL(route.request().url())
    const organizationId = url.pathname.split('/')[4]!
    storeReads.push({ organizationId, state: url.searchParams.get('state'), limit: url.searchParams.get('limit') })
    if (organizationId === 'org-b') return route.fulfill({ status: 403, json: { title: 'Forbidden' } })
    const items = ['north', 'east', 'central', 'market'].map((id, index) => store(id, ['Northside Market', 'Eastside Market', 'Central Market', 'Market Square'][index]!))
    return route.fulfill({ status: 200, json: { canCreate: true, canRegisterCandidateLots: false, hasMore: true, items } })
  })
  return storeReads
}

test('overview shows scoped store records, authorized next steps and a responsive layout', async ({ page }) => {
  const storeReads = await installWorkspaceMocks(page)
  await page.setViewportSize({ width: 1440, height: 1000 })
  await page.goto('/organizations/org-a')

  await expect(page.getByRole('heading', { name: 'Operations overview' })).toBeVisible()
  await expect(page.getByText('No individual store selected')).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Stores in your workspace' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Review setup' }).first()).toHaveAttribute('href', '/organizations/org-a/stores/north')
  await expect(page.getByRole('link', { name: 'Open inventory' }).first()).toHaveAttribute('href', '/organizations/org-a/stores/north/inventory')
  await expect(page.getByRole('link', { name: 'Review stock transfers' })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Review data imports' })).toBeVisible()
  await expect(page.getByText(/Showing 4 store records in this organization/)).toBeVisible()
  await expect(page.getByText(/does not show an organization-wide total/)).toBeVisible()
  await expect(page.getByText(/food saved|forecast|notification count/i)).toHaveCount(0)
  expect(storeReads).toEqual([{ organizationId: 'org-a', state: 'ALL', limit: '4' }])
  await page.screenshot({ path: '../.tools/screenshots/sr007-p13-operations-overview-desktop.png', fullPage: true })

  await page.setViewportSize({ width: 390, height: 844 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
  await page.screenshot({ path: '../.tools/screenshots/sr007-p13-operations-overview-mobile.png', fullPage: true })
})

test('organization switching clears the prior overview and hides store reads without a grant', async ({ page }) => {
  const storeReads = await installWorkspaceMocks(page)
  await page.goto('/organizations/org-a')
  await expect(page.getByText('Northside Market')).toBeVisible()

  await page.getByLabel('Organization', { exact: true }).selectOption('org-b')
  await expect(page).toHaveURL(/\/organizations\/org-b\/stores$/)
  await expect(page.getByRole('heading', { name: 'Riverside Cooperative' })).toBeVisible()
  await page.getByRole('navigation', { name: 'Workspace navigation' }).getByRole('link', { name: 'Operations overview' }).click()
  await expect(page).toHaveURL(/\/organizations\/org-b$/)
  await expect(page.getByText('Store details are outside your current access')).toBeVisible()
  await expect(page.getByText('Northside Market')).toHaveCount(0)
  await expect(page.getByRole('link', { name: 'Review catalog and lot evidence' })).toBeVisible()
  expect(storeReads.some(read => read.organizationId === 'org-b' && read.state === 'ALL')).toBe(false)
})

test('a direct overview URL still follows the server organization access check', async ({ page }) => {
  await installWorkspaceMocks(page)
  await page.route('**/api/v1/organizations/org-hidden', route => route.fulfill({ status: 403, json: { title: 'Forbidden' } }))
  await page.goto('/organizations/org-hidden')

  await expect(page.getByRole('heading', { name: 'Organization unavailable' })).toBeVisible()
  await expect(page.getByRole('heading', { name: 'Operations overview' })).toHaveCount(0)
})
