import { expect, test } from '@playwright/test'
import type { Browser, BrowserContext } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import type { components } from '../src/api/schema'
import { clickWhenAdmitted } from './support/admission'

test('administrator invites, verifies, changes roles and revokes staff while their other organization stays accessible', async ({ browser }) => {
  test.setTimeout(60000)
  const owner = await account(browser)
  const recipient = await account(browser)
  try {
    const orgA = await organization(owner.context, `Cooperative A ${randomUUID()}`)
    const orgB = await organization(recipient.context, `Cooperative B ${randomUUID()}`)
    const ownerPage = await owner.context.newPage()
    await ownerPage.setViewportSize({ width: 390, height: 844 })
    await ownerPage.goto(`/organizations/${orgA}/members`)
    await expect(ownerPage.getByRole('heading', { name: 'Members and access' })).toBeVisible()
    await ownerPage.getByLabel('Recipient email').fill(recipient.email)
    await ownerPage.getByLabel('Reason for invitation').fill('New colleague identity review')
    const invitationCreated = ownerPage.getByText('Invitation created. It has not been emailed.', { exact: false })
    const csrfPath = '/api/v1/auth/csrf'
    const invitationPath = `/api/v1/organizations/${orgA}/invitations`
    const admissionStartedAt = Date.now()
    let admissionSequence = 0
    const admissionEvents: { sequence: number, elapsedMs: number, kind: 'request' | 'response', method: string, path: string, status?: number }[] = []
    const redactedPath = (path: string) => path.replace(orgA, '{organizationId}')
    let syntheticCsrfRejections = 0
    let backendCsrfAttempts = 0
    let backendCsrfRateLimits = 0
    let successfulBackendAdmissions = 0
    let writesAtSyntheticRejection = -1
    let invitationWrites = 0
    ownerPage.on('request', request => {
      const path = new URL(request.url()).pathname
      if (path === csrfPath || path === invitationPath) admissionEvents.push({ sequence: ++admissionSequence,
        elapsedMs: Date.now() - admissionStartedAt, kind: 'request', method: request.method(), path: redactedPath(path) })
      if (request.method() === 'POST' && path === invitationPath) invitationWrites += 1
    })
    ownerPage.on('response', response => {
      const path = new URL(response.url()).pathname
      if (path === csrfPath || path === invitationPath) admissionEvents.push({ sequence: ++admissionSequence,
        elapsedMs: Date.now() - admissionStartedAt, kind: 'response', method: response.request().method(),
        path: redactedPath(path), status: response.status() })
    })
    await ownerPage.route('**/api/v1/auth/csrf', async route => {
      if (!syntheticCsrfRejections) {
        syntheticCsrfRejections += 1
        writesAtSyntheticRejection = invitationWrites
        await route.fulfill({
          status: 429,
          contentType: 'application/problem+json',
          body: JSON.stringify({ status: 429, code: 'AUTH_RATE_LIMITED', title: 'Too Many Requests' }),
        })
        return
      }
      backendCsrfAttempts += 1
      const response = await route.fetch()
      if (response.status() === 429) backendCsrfRateLimits += 1
      if (response.status() === 200) successfulBackendAdmissions += 1
      await route.fulfill({ response })
    })
    await clickWhenAdmitted(ownerPage, ownerPage.getByRole('button', { name: 'Create private invitation' }), invitationCreated)
    await ownerPage.unroute('**/api/v1/auth/csrf')
    expect(syntheticCsrfRejections).toBe(1)
    expect(writesAtSyntheticRejection).toBe(0)
    expect(backendCsrfAttempts).toBe(backendCsrfRateLimits + successfulBackendAdmissions)
    expect(successfulBackendAdmissions).toBe(1)
    expect(invitationWrites).toBe(1)
    const successfulAdmission = admissionEvents.find(event => event.kind === 'response' && event.path === csrfPath && event.status === 200)
    const invitationWrite = admissionEvents.find(event => event.kind === 'request' && event.method === 'POST' && event.path === '/api/v1/organizations/{organizationId}/invitations')
    expect(successfulAdmission).toBeDefined()
    expect(invitationWrite).toBeDefined()
    expect(invitationWrite!.sequence).toBeGreaterThan(successfulAdmission!.sequence)
    console.info(`[staff-invitation-admission] ${JSON.stringify({ syntheticCsrfRejections, backendCsrfAttempts, backendCsrfRateLimits, successfulBackendAdmissions, invitationWrites, events: admissionEvents })}`)
    const privateLink = await ownerPage.getByLabel('Private invitation link').inputValue()
    await expect(invitationCreated).toBeVisible()
    const invitationsResponse = await owner.context.request.get(`/api/v1/organizations/${orgA}/invitations?offset=0&limit=25`)
    expect(invitationsResponse.status()).toBe(200)
    expect((await invitationsResponse.json() as components['schemas']['InvitationPage']).items).toHaveLength(1)
    expect(await ownerPage.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)
    const recipientPage = await recipient.context.newPage()
    await recipientPage.goto(privateLink)
    await expect(recipientPage).toHaveURL(/\/invitations\/accept$/)
    await clickWhenAdmitted(recipientPage, recipientPage.getByRole('button', { name: 'Request membership review' }), recipientPage.getByRole('heading', { name: 'Awaiting administrator review' }))
    await expect(recipientPage.getByRole('heading', { name: 'Awaiting administrator review' })).toBeVisible()
    expect((await recipient.context.request.get(`/api/v1/organizations/${orgA}`)).status()).toBe(404)
    expect((await recipient.context.request.get(`/api/v1/organizations/${orgB}`)).status()).toBe(200)
    await ownerPage.reload()
    await ownerPage.getByRole('button', { name: `Manage access for ${recipient.email}`, exact: true }).click()
    await ownerPage.getByLabel('Access operation').selectOption('APPROVE')
    await ownerPage.getByLabel('Verified account reference', { exact: true }).fill(recipient.id)
    await ownerPage.getByRole('checkbox', { name: 'I independently verified' }).check()
    await ownerPage.getByLabel('Reason for access change').fill('Verified intended colleague and signed-in account reference')
    await ownerPage.getByRole('button', { name: 'Apply access change' }).click()
    await expect.poll(async () => (await recipient.context.request.get(`/api/v1/organizations/${orgA}`)).status()).toBe(200)
    await recipientPage.goto(`/organizations/${orgA}/members`)
    await expect(recipientPage.getByRole('heading', { name: 'Access management unavailable' })).toBeVisible()
    await expect(recipientPage.getByText(owner.email, { exact: true })).toHaveCount(0)
    await changeRole('ORG_ADMIN')
    await recipientPage.getByRole('button', { name: 'Check access again' }).click()
    await expect(recipientPage.getByRole('heading', { name: 'Members and access' })).toBeVisible()
    await changeRole('MEMBER')
    await recipientPage.getByRole('button', { name: 'Reload access' }).click()
    await expect(recipientPage.getByRole('heading', { name: 'Access management unavailable' })).toBeVisible()
    await expect(recipientPage.getByText(owner.email, { exact: true })).toHaveCount(0)
    await ownerPage.getByRole('button', { name: `Manage access for ${recipient.email}`, exact: true }).click()
    await ownerPage.getByLabel('Access operation').selectOption('REVOKE')
    await ownerPage.getByLabel('Reason for access change').fill('Staff assignment ended')
    await ownerPage.getByRole('checkbox', { name: `I confirm revoking ${recipient.email}'s organization membership and its store grants.` }).check()
    await ownerPage.getByRole('button', { name: 'Apply access change' }).click()
    await expect.poll(async () => (await recipient.context.request.get(`/api/v1/organizations/${orgA}`)).status()).toBe(404)
    expect((await recipient.context.request.get('/api/v1/auth/me')).status()).toBe(200)
    expect((await recipient.context.request.get(`/api/v1/organizations/${orgB}`)).status()).toBe(200)
    await recipientPage.reload()
    await expect(recipientPage.getByRole('heading', { name: 'Organization unavailable' })).toBeVisible()
    expect(await recipientPage.evaluate(() => Object.keys(localStorage).length + Object.keys(sessionStorage).length)).toBe(0)

    async function changeRole(role: 'ORG_ADMIN' | 'MEMBER') {
      await ownerPage.getByRole('button', { name: `Manage access for ${recipient.email}`, exact: true }).click()
      await ownerPage.getByLabel('Access operation').selectOption('CHANGE_ROLE')
      await ownerPage.getByLabel('New organization role').selectOption(role)
      await ownerPage.getByLabel('Reason for access change').fill('Reviewed responsibility update')
      const confirmation = role === 'ORG_ADMIN'
        ? `I understand promoting ${recipient.email} to Org Admin revokes their existing store grants.`
        : `I understand demoting ${recipient.email} to Member removes Org Admin privileges; store access must be granted again.`
      await ownerPage.getByRole('checkbox', { name: confirmation }).check()
      await ownerPage.getByRole('button', { name: 'Apply access change' }).click()
      await expect.poll(async () => {
        const response = await owner.context.request.get(`/api/v1/organizations/${orgA}/members`)
        const body = await response.json() as { items: { userId: string, role: string }[] }
        return body.items.find(member => member.userId === recipient.id)?.role
      }).toBe(role)
    }
  } finally { await Promise.all([closeContext(owner.context), closeContext(recipient.context)]) }
})

async function closeContext(context: BrowserContext) {
  try {
    await context.close()
  } catch (error) {
    if (error instanceof Error && /Target page, context or browser has been closed|Target\.disposeBrowserContext|Test ended/.test(error.message)) return
    throw error
  }
}

async function admitted<T>(operation: () => Promise<{ status(): number, json(): Promise<T> }>, expected: number): Promise<T> {
  let data: T | undefined
  await expect.poll(async () => {
    const response = await operation()
    if (response.status() === 429) return false
    expect(response.status()).toBe(expected)
    data = await response.json()
    return true
  }, { timeout: 12000, intervals: [1100, 2100, 4100] }).toBe(true)
  return data!
}
async function write(context: BrowserContext, path: string, data: unknown, expected: number) {
  const csrf = await admitted(() => context.request.get('/api/v1/auth/csrf'), 200) as { token: string }
  return admitted(() => context.request.post(path, { headers: { 'X-CSRF-TOKEN': csrf.token }, data }), expected)
}
async function account(browser: Browser) {
  const context = await browser.newContext()
  const email = `staff-${randomUUID()}@example.test`
  const credentials = { email, password: 'real-staff-access-passphrase' }
  await write(context, '/api/v1/auth/sign-up', credentials, 202)
  const actor = await write(context, '/api/v1/auth/sign-in', credentials, 200) as { id: string }
  return { context, email, id: actor.id }
}
async function organization(context: BrowserContext, name: string) {
  const created = await write(context, '/api/v1/organizations', { requestId: randomUUID(), name }, 201) as { id: string }
  return created.id
}
