import { expect, test } from '@playwright/test'
import type { BrowserContext, Locator, Page } from '@playwright/test'
import { execFileSync } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { components } from '../src/api/schema'
import { clickWhenAdmitted } from './support/admission'
import { utcDateTimeLocalValue } from './support/utc-datetime'

const repository = resolve(dirname(fileURLToPath(import.meta.url)), '../..')

function futureUtcInstant(offsetMs: number, second: number): Date {
  const instant = new Date(Date.now() + offsetMs)
  instant.setUTCSeconds(second, 0)
  return instant
}

function expectSameInstant(actual: string, expected: Date) {
  expect(new Date(actual).getTime()).toBe(expected.getTime())
}

function expectScheduledRequest(body: components['schemas']['CostRevisionRequest'] | undefined, lane: components['schemas']['LaneResponse'], instant: Date) {
  expect(body).toMatchObject({ laneVersion: lane.version, expectedRevision: lane.latestRevision, effectiveAt: instant.toISOString() })
}

function expectCurrentCostUnchanged(before: components['schemas']['LaneResponse'], after: components['schemas']['LaneResponse']) {
  if (!before.currentCost) throw new Error('Expected an active lane cost before scheduling a future revision.')
  expect(after.currentCost).toMatchObject({
    id: before.currentCost.id,
    revision: before.currentCost.revision,
    costAmount: before.currentCost.costAmount,
    currencyCode: before.currentCost.currencyCode,
    durationMinutes: before.currentCost.durationMinutes,
  })
}

test.use({ trace: 'retain-on-failure' })

test('scheduled lane costs can be reviewed, cancelled and reconciled across a Compose restart', async ({ browser }) => {
  test.setTimeout(300000)
  test.skip(!process.env.STOCKRESCUE_TEST_PROJECT || !process.env.STOCKRESCUE_TEST_ENV_FILE,
    'Run this browser scenario through the Compose integration check.')

  const context = await browser.newContext({ viewport: { width: 1280, height: 900 } })
  try {
    const credentials = { email: `configuration-${randomUUID()}@example.test`, password: 'real-configuration-owner-passphrase' }
    await write(context, '/api/v1/auth/sign-up', credentials, 202)
    await write(context, '/api/v1/auth/sign-in', credentials, 200)
    const org = await write(context, '/api/v1/organizations', { requestId: randomUUID(), name: 'Configured cooperative' }, 201) as { id: string }
    const activeOrganization = await write(context, '/api/v1/auth/active-organization', { organizationId: org.id }, 200) as { id: string }
    expect(activeOrganization.id).toBe(org.id)
    const stores: components['schemas']['StoreResponse'][] = []
    for (const code of ['NORTH', 'SOUTH', 'EAST', 'WEST']) {
      stores.push(await write(context, `/api/v1/organizations/${org.id}/stores`, {
        requestId: randomUUID(), code, name: `${code} shop`, zoneId: 'Europe/Warsaw',
      }, 201) as components['schemas']['StoreResponse'])
    }

    const page = await context.newPage()
    for (const [index, store] of stores.entries()) {
      if (!index) await page.goto(`/organizations/${org.id}/stores/${store.id}/storage-zones`)
      else await openZones(page, store.name)
      await expect(page.getByRole('heading', { name: 'No storage zones' })).toBeVisible()
      await page.getByLabel('Zone name', { exact: true }).fill(`${store.code} ambient`)
      await page.getByLabel('Temperature class').selectOption('AMBIENT')
      await clickWhenAdmitted(page, page.getByRole('button', { name: 'Create zone', exact: true }), page.getByRole('heading', { name: `${store.code} ambient`, exact: true }))
      await expect(page.getByRole('status')).toHaveText('Storage zone configuration saved.')
      await expect(page.getByLabel('Zone name', { exact: true })).toHaveValue('')
    }

    const chilledZones: string[] = []
    const ambientZones: string[] = []
    for (const [index, store] of stores.entries()) {
      const zones = await context.request.get(`/api/v1/organizations/${org.id}/stores/${store.id}/storage-zones?offset=0&limit=100`)
      const pageOfZones = await zones.json() as components['schemas']['ZonePageResponse']
      ambientZones[index] = pageOfZones.items.find(zone => zone.name === `${store.code} ambient`)!.id
    }
    for (const [index, store] of stores.slice(0, 2).entries()) {
      await openZones(page, store.name)
      const name = `${store.code} chilled`
      await page.getByLabel('Zone name', { exact: true }).fill(name)
      await page.getByLabel('Temperature class').selectOption('CHILLED')
      await clickWhenAdmitted(page, page.getByRole('button', { name: 'Create zone', exact: true }), page.getByRole('heading', { name, exact: true }))
      const zones = await context.request.get(`/api/v1/organizations/${org.id}/stores/${store.id}/storage-zones?offset=0&limit=100`)
      const pageOfZones = await zones.json() as components['schemas']['ZonePageResponse']
      chilledZones[index] = pageOfZones.items.find(zone => zone.name === name)!.id
    }

    await page.getByRole('navigation', { name: 'Workspace navigation', exact: true }).getByRole('link', { name: 'Transport lanes', exact: true }).click()
    await expect(page.getByRole('heading', { name: 'No transport lanes' })).toBeVisible()
    await page.getByLabel('Origin store', { exact: true }).selectOption(stores[0]!.id)
    await page.getByLabel('Destination store', { exact: true }).selectOption(stores[1]!.id)
    await page.getByLabel('Origin zone', { exact: true }).selectOption({ label: 'NORTH ambient · AMBIENT' })
    await page.getByLabel('Destination zone', { exact: true }).selectOption({ label: 'SOUTH ambient · AMBIENT' })
    await page.getByLabel('Reason for lane configuration').fill('Approved ambient route configuration')
    let laneCreatePosts = 0
    const laneCreatePath = `**/api/v1/organizations/${org.id}/transport-lanes`
    await page.route(laneCreatePath, async route => {
      if (route.request().method() !== 'POST') return route.continue()
      laneCreatePosts += 1
      const committed = await route.fetch()
      expect(committed.status()).toBe(201)
      await route.abort('failed')
    })
    await page.getByRole('button', { name: 'Create lane', exact: true }).click()
    await expect(page.getByRole('status').filter({ hasText: 'An existing lane was found after the creation result became uncertain.' })).toBeVisible()
    const recoveredLaneLink = page.getByRole('link', { name: 'Open existing lane', exact: true })
    await expect(recoveredLaneLink).toBeVisible()
    expect(await recoveredLaneLink.getAttribute('href')).toMatch(new RegExp(`^/organizations/${org.id}/transport-lanes/[0-9a-f-]{36}$`))
    expect(laneCreatePosts).toBe(1)
    await page.unroute(laneCreatePath)
    await recoveredLaneLink.click()
    const laneSummary = page.getByRole('region', { name: 'Lane configuration summary', exact: true })
    await expectLaneStatus(page, 'UNCONFIGURED')
    await expectUnavailableLaneCosts(laneSummary)

    for (const amount of ['999999999999999.9999', '12.34']) {
      await page.getByLabel('Cost amount', { exact: true }).fill(amount)
      await page.getByLabel('Currency', { exact: true }).selectOption('PLN')
      await page.getByLabel('Journey duration (minutes)').fill('45')
      await page.getByLabel('Reason for cost revision').fill('Reviewed carrier quote')
      await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
      await expect(page.getByText(`${amount === '12.34' ? '12.3400' : amount} PLN`, { exact: true }).first()).toBeVisible()
    }
    await expect(page.getByRole('heading', { name: 'Revision 1', exact: true })).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Revision 2', exact: true })).toBeVisible()

    const laneUrl = page.url()
    const lanePath = new URL(laneUrl).pathname
    const laneId = lanePath.split('/').at(-1)!
    const apiLanePath = `/api/v1/organizations/${org.id}/transport-lanes/${laneId}`
    const historyPath = `${apiLanePath}/revisions`
    const scheduledRequestBodies: components['schemas']['CostRevisionRequest'][] = []
    page.on('request', request => {
      if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/revisions')) {
        scheduledRequestBodies.push(request.postDataJSON() as components['schemas']['CostRevisionRequest'])
      }
    })

    await page.getByLabel('Cost amount', { exact: true }).fill('99.99')
    await page.getByLabel('Currency', { exact: true }).selectOption('EUR')
    await page.getByLabel('Journey duration (minutes)').fill('60')
    await page.getByLabel('Schedule a future revision in UTC').check()
    const scheduledAtInstant = futureUtcInstant(86400000, 0)
    const scheduledAt = utcDateTimeLocalValue(scheduledAtInstant)
    const revisionTwoLane = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    const scheduledAtField = page.getByLabel('Effective time (UTC)', { exact: true })
    await scheduledAtField.fill(scheduledAt)
    await expect(scheduledAtField).toHaveValue(scheduledAt)
    await page.getByLabel('Reason for cost revision').fill('Tomorrow approved carrier quote')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expect(page.getByRole('heading', { name: 'Revision 3', exact: true })).toBeVisible()
    expectScheduledRequest(scheduledRequestBodies.at(-1), revisionTwoLane, scheduledAtInstant)
    await expect(page.getByText('Scheduled future revision', { exact: true })).toBeVisible()
    await expect(page.getByText('12.3400 PLN', { exact: true }).first()).toBeVisible()

    await page.getByLabel('Cost amount', { exact: true }).fill('105.50')
    await page.getByLabel('Currency', { exact: true }).selectOption('EUR')
    await page.getByLabel('Journey duration (minutes)').fill('70')
    await page.getByLabel('Schedule a future revision in UTC').check()
    const secondScheduledAtInstant = futureUtcInstant(172800000, 1)
    const secondScheduledAt = utcDateTimeLocalValue(secondScheduledAtInstant)
    const revisionThreeLane = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    const secondScheduledAtField = page.getByLabel('Effective time (UTC)', { exact: true })
    await secondScheduledAtField.fill(secondScheduledAt)
    await expect(secondScheduledAtField).toHaveValue(secondScheduledAt)
    await page.getByLabel('Reason for cost revision').fill('Later approved carrier quote')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expect(page.getByRole('heading', { name: 'Revision 4', exact: true })).toBeVisible()
    expectScheduledRequest(scheduledRequestBodies.at(-1), revisionThreeLane, secondScheduledAtInstant)

    const beforeUnsafeEdit = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    const rejected = await write(context, apiLanePath, {
      originZoneId: chilledZones[0], destinationZoneId: chilledZones[1], active: true,
      version: beforeUnsafeEdit.version, reason: 'Verify pending schedule blocks a zone edit',
    }, 409, 'PATCH') as components['schemas']['ApiProblem']
    expect(rejected.code).toBe('SCHEDULED_REVISIONS_PENDING')

    const scheduledHistory = await (await context.request.get(`${historyPath}?offset=0&limit=25`)).json() as components['schemas']['RevisionPageResponse']
    const scheduledRevisions = scheduledHistory.items.filter(revision => [3, 4].includes(revision.revision))
    expect(scheduledRevisions).toHaveLength(2)
    expect(scheduledRevisions.every(revision => revision.cancellation === null)).toBe(true)
    expectSameInstant(scheduledRevisions.find(revision => revision.revision === 3)!.effectiveAt, scheduledAtInstant)
    expectSameInstant(scheduledRevisions.find(revision => revision.revision === 4)!.effectiveAt, secondScheduledAtInstant)
    const laneWithScheduledRevisions = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    expectCurrentCostUnchanged(revisionTwoLane, laneWithScheduledRevisions)
    expect((await context.request.get(apiLanePath)).status()).toBe(200)

    let cancellationPosts = 0
    let cancellationResolutionPosts = 0
    const reconciliationEvents: string[] = []
    page.on('request', request => {
      const path = new URL(request.url()).pathname
      if (request.method() === 'POST' && path.endsWith('/scheduled-revisions/cancel')) cancellationPosts += 1
      if (request.method() === 'POST' && path.endsWith('/scheduled-revisions/cancellation-resolution')) cancellationResolutionPosts += 1
      if (path === '/api/v1/auth/csrf' || path === apiLanePath || path.endsWith('/scheduled-revisions/cancel') || path.endsWith('/scheduled-revisions/cancellation-resolution')) {
        reconciliationEvents.push(`${Date.now()} -> ${request.method()} ${path}`)
      }
    })
    page.on('response', response => {
      const path = new URL(response.url()).pathname
      if (path === '/api/v1/auth/csrf' || path === apiLanePath || path.endsWith('/scheduled-revisions/cancel') || path.endsWith('/scheduled-revisions/cancellation-resolution')) {
        reconciliationEvents.push(`${Date.now()} <- ${response.status()} ${path}`)
      }
    })
    page.on('requestfailed', request => {
      const path = new URL(request.url()).pathname
      if (path === '/api/v1/auth/csrf' || path === apiLanePath || path.endsWith('/scheduled-revisions/cancel') || path.endsWith('/scheduled-revisions/cancellation-resolution')) {
        reconciliationEvents.push(`${Date.now()} x ${request.method()} ${path}: ${request.failure()?.errorText ?? 'unknown'}`)
      }
    })
    await page.getByRole('button', { name: 'Review and cancel scheduled costs' }).click()
    await expect(page.getByRole('heading', { name: 'Review and cancel scheduled costs' })).toBeVisible()
    const scheduledList = page.getByRole('list', { name: 'Scheduled cost revisions to cancel' })
    for (const revision of scheduledRevisions) {
      await expect(scheduledList.getByText(`Revision ${revision.revision} · ${revision.id}`, { exact: true })).toBeVisible()
      await expect(scheduledList.getByText(`${revision.costAmount} ${revision.currencyCode} · ${revision.durationMinutes} minutes`, { exact: true })).toBeVisible()
      await expect(scheduledList.getByText(`Effective time (UTC): ${revision.effectiveAt}`, { exact: true })).toBeVisible()
    }
    await expect(page.getByRole('button', { name: 'Cancel all 2 scheduled revisions' })).toBeDisabled()
    await page.getByLabel('Reason for cancelling scheduled costs').fill('Carrier agreement changed before the planned start')
    await page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.').check()
    await page.getByRole('button', { name: 'Reload saved configuration' }).click()
    await expect(page.getByRole('region', { name: 'Review and cancel scheduled costs' })).toHaveCount(0)
    expect(cancellationPosts).toBe(0)

    await page.getByRole('button', { name: 'Review and cancel scheduled costs' }).click()
    const refreshedScheduledList = page.getByRole('list', { name: 'Scheduled cost revisions to cancel' })
    for (const revision of scheduledRevisions) {
      await expect(refreshedScheduledList.getByText(`Revision ${revision.revision} · ${revision.id}`, { exact: true })).toBeVisible()
    }
    await expect(page.getByLabel('Reason for cancelling scheduled costs')).toHaveValue('')
    await expect(page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.')).not.toBeChecked()
    await expect(page.getByRole('button', { name: 'Cancel all 2 scheduled revisions' })).toBeDisabled()
    await page.getByRole('button', { name: 'Close review without cancelling' }).click()
    expect(cancellationPosts).toBe(0)
    const laneBeforeIndependentCancel = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    expect(laneBeforeIndependentCancel.originZoneId).toBe(beforeUnsafeEdit.originZoneId)
    expect(laneBeforeIndependentCancel.destinationZoneId).toBe(beforeUnsafeEdit.destinationZoneId)

    let dropCommittedResponse = true
    let reconciliationReadFailures = 3
    await page.getByRole('button', { name: 'Review and cancel scheduled costs' }).click()
    await page.getByLabel('Reason for cancelling scheduled costs').fill('Carrier agreement changed before the planned start')
    await page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.').check()
    await page.route(`**${apiLanePath}`, async route => {
      if (route.request().method() === 'GET' && reconciliationReadFailures > 0) {
        reconciliationReadFailures -= 1
        await route.abort('failed')
        return
      }
      await route.continue()
    })
    await page.route('**/scheduled-revisions/cancel', async route => {
      if (!dropCommittedResponse) return route.continue()
      dropCommittedResponse = false
      const committed = await route.fetch()
      expect(committed.status()).toBe(200)
      await route.abort('failed')
    })
    await page.getByRole('button', { name: 'Cancel all 2 scheduled revisions' }).click()

    const expectLaneRecoveryBlocked = async () => {
      await expect(page.getByRole('heading', { name: 'Lane state needs reconciliation' })).toBeVisible()
      await expect(page.getByRole('button', { name: 'Save lane configuration' })).toHaveCount(0)
      await expect(page.getByRole('button', { name: 'Review and cancel scheduled costs' })).toHaveCount(0)
      await expect(page.getByRole('button', { name: 'Approve cost revision' })).toHaveCount(0)
      await expect(page.getByRole('button', { name: 'Reload lane and history before continuing' })).toBeEnabled()
    }
    const expectResolutionPosts = async (expectedResolutionPosts: number) => {
      try {
        await expect.poll(() => cancellationResolutionPosts, { timeout: 10000 }).toBe(expectedResolutionPosts)
      } catch (error) {
        console.log(`Cancellation reconciliation events:\n${reconciliationEvents.join('\n')}`)
        console.log(`Visible alerts: ${(await page.locator('[role="alert"]').allTextContents()).join(' | ')}`)
        throw error
      }
    }
    const retryLaneRecovery = async (expectedResolutionPosts: number) => {
      await page.getByRole('button', { name: 'Reload lane and history before continuing' }).click()
      await expectResolutionPosts(expectedResolutionPosts)
      await expectLaneRecoveryBlocked()
    }
    await expectLaneRecoveryBlocked()
    for (let retry = 0; retry < 2; retry += 1) {
      await retryLaneRecovery(2 + retry)
    }
    await page.getByRole('button', { name: 'Reload lane and history before continuing' }).click()
    await expectResolutionPosts(4)
    await expect(page.locator('[role="status"]').filter({ hasText: 'Saved history confirms 2 reviewed scheduled costs cancelled.' })).toBeVisible()
    await page.unroute('**/scheduled-revisions/cancel')
    await page.unroute(`**${apiLanePath}`)
    expect(cancellationPosts).toBe(1)
    expect(cancellationResolutionPosts).toBe(4)
    expect(reconciliationReadFailures).toBe(0)
    const independentlyCancelled = await (await context.request.get(historyPath)).json() as components['schemas']['RevisionPageResponse']
    expect(scheduledRevisions.every(scheduled => independentlyCancelled.items.find(item => item.id === scheduled.id)?.cancellation !== null)).toBe(true)
    const laneAfterIndependentCancel = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    expect(laneAfterIndependentCancel.originZoneId).toBe(beforeUnsafeEdit.originZoneId)
    expect(laneAfterIndependentCancel.destinationZoneId).toBe(beforeUnsafeEdit.destinationZoneId)

    await page.getByLabel('Cost amount', { exact: true }).fill('14.50')
    await page.getByLabel('Currency', { exact: true }).selectOption('PLN')
    await page.getByLabel('Journey duration (minutes)').fill('45')
    await page.getByLabel('Reason for cost revision').fill('Approved current carrier quote after schedule cancellation')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expectCurrentRevision(page, 5, '14.5000 PLN · 45 minutes')
    await expect(page.getByText('Carrier agreement changed before the planned start', { exact: true }).first()).toBeVisible()

    await page.getByLabel('Cost amount', { exact: true }).fill('99.99')
    await page.getByLabel('Currency', { exact: true }).selectOption('EUR')
    await page.getByLabel('Journey duration (minutes)').fill('60')
    await page.getByLabel('Schedule a future revision in UTC').check()
    const zoneChangeScheduledAtInstant = futureUtcInstant(86400000, 0)
    const zoneChangeScheduledAt = utcDateTimeLocalValue(zoneChangeScheduledAtInstant)
    const laneBeforeRevisionSix = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    const zoneChangeScheduledAtField = page.getByLabel('Effective time (UTC)', { exact: true })
    await zoneChangeScheduledAtField.fill(zoneChangeScheduledAt)
    await expect(zoneChangeScheduledAtField).toHaveValue(zoneChangeScheduledAt)
    await page.getByLabel('Reason for cost revision').fill('Tomorrow chilled carrier quote')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expect(page.getByRole('heading', { name: 'Revision 6', exact: true })).toBeVisible()
    expectScheduledRequest(scheduledRequestBodies.at(-1), laneBeforeRevisionSix, zoneChangeScheduledAtInstant)
    const zoneChangeHistory = await (await context.request.get(historyPath)).json() as components['schemas']['RevisionPageResponse']
    const scheduledRevision = zoneChangeHistory.items.find(revision => revision.revision === 6)!
    expectSameInstant(scheduledRevision.effectiveAt, zoneChangeScheduledAtInstant)
    const laneAfterRevisionSix = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    expectCurrentCostUnchanged(laneBeforeRevisionSix, laneAfterRevisionSix)

    await page.reload()
    for (const revision of [1, 2, 3, 4, 5, 6]) await expect(page.getByRole('heading', { name: `Revision ${revision}`, exact: true })).toBeVisible()
    await page.setViewportSize({ width: 390, height: 844 })
    await page.getByLabel('Origin zone', { exact: true }).selectOption({ label: 'NORTH chilled · CHILLED' })
    await page.getByLabel('Destination zone', { exact: true }).selectOption({ label: 'SOUTH chilled · CHILLED' })
    await page.getByLabel('Reason for lane configuration').fill('Use compatible chilled storage areas')
    await page.getByRole('button', { name: 'Save lane configuration' }).click()

    await expect(page.getByRole('heading', { name: 'Review future costs before changing lane zones' })).toBeVisible()
    const zoneReviewList = page.getByRole('list', { name: 'Scheduled cost revisions to cancel' })
    await expect(zoneReviewList.getByText(`Revision ${scheduledRevision.revision} · ${scheduledRevision.id}`, { exact: true })).toBeVisible()
    await expect(zoneReviewList.getByText(`Effective time (UTC): ${scheduledRevision.effectiveAt}`, { exact: true })).toBeVisible()
    const laneDuringReview = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
    expect(laneDuringReview.originZoneId).toBe(beforeUnsafeEdit.originZoneId)
    expect(laneDuringReview.destinationZoneId).toBe(beforeUnsafeEdit.destinationZoneId)
    const stillScheduled = await (await context.request.get(historyPath)).json() as components['schemas']['RevisionPageResponse']
    expect(stillScheduled.items.find(revision => revision.id === scheduledRevision.id)?.cancellation).toBeNull()

    await page.getByLabel('Reason for cancelling scheduled costs').fill('Carrier agreement changed before the planned start')
    await page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.').check()
    await page.getByRole('button', { name: 'Cancel all 1 scheduled revision' }).click()
    await expect(page.locator('[role="status"]').filter({ hasText: 'Cancelled 1 scheduled revision' })).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Review future costs before changing lane zones' })).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Save lane configuration' })).toBeEnabled()
    const afterCancellation = await (await context.request.get(historyPath)).json() as components['schemas']['RevisionPageResponse']
    const cancelledRevision = afterCancellation.items.find(revision => revision.id === scheduledRevision.id)
    expectSameInstant(cancelledRevision!.effectiveAt, zoneChangeScheduledAtInstant)
    const cancellation = cancelledRevision?.cancellation
    expect(cancellation).not.toBeNull()
    expect(cancellation?.reason).toBe('Carrier agreement changed before the planned start')

    await page.getByRole('button', { name: 'Save lane configuration' }).click()
    await expectLaneStatus(page, 'UNCONFIGURED')
    await expect(page.getByText('The current zones differ from the cost evidence. Approve a new cost revision.', { exact: true })).toBeVisible()
    await expect(page.getByText('Historical zone evidence differs from the lane\'s current zone pair.', { exact: true }).first()).toBeVisible()
    await expectUnavailableLaneCosts(laneSummary)
    await expect(page.getByLabel('Origin zone', { exact: true })).toHaveValue(chilledZones[0]!)
    await expect(page.getByLabel('Destination zone', { exact: true })).toHaveValue(chilledZones[1]!)

    await page.getByLabel('Cost amount', { exact: true }).fill('16.75')
    await page.getByLabel('Currency', { exact: true }).selectOption('PLN')
    await page.getByLabel('Journey duration (minutes)').fill('50')
    await page.getByLabel('Reason for cost revision').fill('Approved chilled route quote')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expectLaneStatus(page, 'CONFIGURED')
    await expectCurrentRevision(page, 7, '16.7500 PLN · 50 minutes')
    await expect(page.getByText('Cancelled scheduled revision', { exact: true }).first()).toBeVisible()
    await expect(page.getByText('Carrier agreement changed before the planned start', { exact: true }).first()).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

    restartBackend()
    await expect.poll(async () => (await context.request.get('/api/v1/auth/me')).status(), { timeout: 60000, intervals: [1000, 2000, 4000] }).toBe(200)
    await page.reload()
    await expectLaneStatus(page, 'CONFIGURED')
    await expectCurrentRevision(page, 7, '16.7500 PLN · 50 minutes')
    await expect(page.getByText('Cancelled scheduled revision', { exact: true }).first()).toBeVisible()
    await expect(page.getByText('Carrier agreement changed before the planned start', { exact: true }).first()).toBeVisible()
    await expect(page.getByRole('heading', { name: 'Revision 3', exact: true })).toBeVisible()
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

    await page.setViewportSize({ width: 1280, height: 900 })
    await expect(page.getByRole('heading', { name: 'Review future costs before changing lane zones' })).toHaveCount(0)
    await expectLaneStatus(page, 'CONFIGURED')
    await expectCurrentRevision(page, 7, '16.7500 PLN · 50 minutes')

    const laneCollection = `/api/v1/organizations/${org.id}/transport-lanes`
    let recoveryLane = await write(context, laneCollection, {
      originStoreId: stores[2]!.id, destinationStoreId: stores[3]!.id,
      originZoneId: ambientZones[2], destinationZoneId: ambientZones[3], reason: 'Configure recovery route between active stores',
    }, 201) as components['schemas']['LaneResponse']
    recoveryLane = await write(context, `${laneCollection}/${recoveryLane.id}/revisions`, {
      laneVersion: recoveryLane.version, expectedRevision: recoveryLane.latestRevision,
      costAmount: '21.00', currencyCode: 'PLN', durationMinutes: 55, reason: 'Approve current recovery route cost',
    }, 201) as components['schemas']['LaneResponse']
    recoveryLane = await write(context, `${laneCollection}/${recoveryLane.id}/revisions`, {
      laneVersion: recoveryLane.version, expectedRevision: recoveryLane.latestRevision,
      costAmount: '23.00', currencyCode: 'PLN', durationMinutes: 55,
      effectiveAt: new Date(Date.now() + 86400000).toISOString(), reason: 'Schedule recovery route cost',
    }, 201) as components['schemas']['LaneResponse']
    recoveryLane = await write(context, `${laneCollection}/${recoveryLane.id}`, {
      originZoneId: recoveryLane.originZoneId, destinationZoneId: recoveryLane.destinationZoneId,
      active: false, version: recoveryLane.version, reason: 'Temporarily suspend the recovery route',
    }, 200, 'PATCH') as components['schemas']['LaneResponse']
    const recoveryLaneUrl = `/organizations/${org.id}/transport-lanes/${recoveryLane.id}`
    await page.setViewportSize({ width: 390, height: 844 })
    await page.goto(recoveryLaneUrl)
    await expect(page.getByText(/To recover this lane, select compatible active zones/)).toBeVisible()
    await page.getByRole('button', { name: 'Review and cancel scheduled costs' }).click()
    await expect(page.getByRole('heading', { name: 'Review and cancel scheduled costs' })).toBeVisible()
    await expect(page.getByText('Revision 2 ·', { exact: false })).toBeVisible()
    await page.getByLabel('Reason for cancelling scheduled costs').fill('Route paused before the revised carrier plan starts')
    await page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.').check()
    await page.getByRole('button', { name: 'Cancel all 1 scheduled revision' }).click()
    await expect(page.locator('[role="status"]').filter({ hasText: 'Saved history confirms 1 reviewed scheduled cost cancelled.' })).toBeVisible()

    await page.getByLabel('Lane enabled for new configuration').check()
    await expect(page.getByLabel('Origin zone', { exact: true })).toBeVisible()
    await page.getByLabel('Origin zone', { exact: true }).selectOption(ambientZones[2]!)
    await page.getByLabel('Destination zone', { exact: true }).selectOption(ambientZones[3]!)
    await page.getByLabel('Reason for lane configuration').fill('Restore route with compatible active zones')
    await page.getByRole('button', { name: 'Save lane configuration' }).click()
    await expectLaneStatus(page, 'CONFIGURED')
    await page.getByLabel('Cost amount', { exact: true }).fill('22.50')
    await page.getByLabel('Currency', { exact: true }).selectOption('PLN')
    await page.getByLabel('Journey duration (minutes)').fill('48')
    await page.getByLabel('Reason for cost revision').fill('Approve fresh cost after lane recovery')
    await page.getByRole('button', { name: 'Approve cost revision', exact: true }).click()
    await expectLaneStatus(page, 'CONFIGURED')
    await expectCurrentRevision(page, 3, '22.5000 PLN · 48 minutes')

    recoveryLane = await (await context.request.get(`${laneCollection}/${recoveryLane.id}`)).json() as components['schemas']['LaneResponse']
    recoveryLane = await write(context, `${laneCollection}/${recoveryLane.id}/revisions`, {
      laneVersion: recoveryLane.version, expectedRevision: recoveryLane.latestRevision,
      costAmount: '25.00', currencyCode: 'PLN', durationMinutes: 50,
      effectiveAt: new Date(Date.now() + 86400000).toISOString(), reason: 'Schedule final route price before store closure',
    }, 201) as components['schemas']['LaneResponse']
    const archivedStore = await (await context.request.get(`/api/v1/organizations/${org.id}/stores/${stores[2]!.id}`)).json() as components['schemas']['StoreResponse']
    await write(context, `/api/v1/organizations/${org.id}/stores/${stores[2]!.id}/archive`, {
      version: archivedStore.version, reason: 'Close the east store after its final scheduled route',
    }, 200)
    await page.goto(recoveryLaneUrl)
    await expect(page.getByText('An endpoint store is archived. Future costs can still be cancelled for audit, but transport cannot be re-enabled while that store remains archived.')).toBeVisible()
    await expect(page.getByRole('button', { name: 'Save lane configuration' })).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Approve cost revision', exact: true })).toHaveCount(0)
    await page.getByRole('button', { name: 'Review and cancel scheduled costs' }).click()
    await page.getByLabel('Reason for cancelling scheduled costs').fill('Store archived before the approved route price starts')
    await page.getByLabel('I reviewed the listed revisions and confirm cancelling all of them.').check()
    await page.getByRole('button', { name: 'Cancel all 1 scheduled revision' }).click()
    await expect(page.locator('[role="status"]').filter({ hasText: 'Saved history confirms 1 reviewed scheduled cost cancelled.' })).toBeVisible()
    const archivedLaneState = await (await context.request.get(`${laneCollection}/${recoveryLane.id}`)).json() as components['schemas']['LaneResponse']
    expect(archivedLaneState.status).toBe('INACTIVE')
    await expectLaneStatus(page, 'INACTIVE')
    await expect(page.getByText('An endpoint store is archived. Future costs can still be cancelled for audit, but transport cannot be re-enabled while that store remains archived.')).toBeVisible()

    const outsider = await browser.newContext({ viewport: { width: 390, height: 844 } })
    try {
      const otherCredentials = { email: `read-only-${randomUUID()}@example.test`, password: 'real-read-only-account-passphrase' }
      await write(outsider, '/api/v1/auth/sign-up', otherCredentials, 202)
      await write(outsider, '/api/v1/auth/sign-in', otherCredentials, 200)
      const latestLane = await (await context.request.get(apiLanePath)).json() as components['schemas']['LaneResponse']
      const denied = await write(outsider, `${apiLanePath}/scheduled-revisions/cancel`, {
        laneVersion: latestLane.version, expectedRevision: latestLane.latestRevision,
        reason: 'This account has no lane management authority',
      }, 404) as components['schemas']['ApiProblem']
      expect(denied.code).toBe('RESOURCE_NOT_FOUND')
      const outsiderPage = await outsider.newPage()
      await outsiderPage.goto(laneUrl)
      await expect(outsiderPage.getByRole('heading', { name: 'Organization unavailable' })).toBeVisible()
      await expect(outsiderPage.getByRole('button', { name: /Cancel all .* scheduled revision/ })).toHaveCount(0)
      expect(await outsiderPage.evaluate(() => Object.keys(localStorage).length + Object.keys(sessionStorage).length)).toBe(0)
    } finally { await outsider.close() }

    expect(await page.evaluate(() => Object.keys(localStorage).length + Object.keys(sessionStorage).length)).toBe(0)
  } finally { await closeContext(context) }
})

async function openZones(page: Page, storeName: string) {
  await test.step(`Open storage zones for ${storeName}`, async () => {
    const startedAt = Date.now()
    const navigation = page.getByRole('navigation', { name: 'Workspace navigation', exact: true })
    const storesLink = navigation.getByRole('link', { name: 'Stores', exact: true })
    await expect(storesLink).toBeVisible({ timeout: 10000 })
    await storesLink.click()
    await page.getByRole('link', { name: storeName, exact: true }).click()
    await page.getByRole('link', { name: 'Storage zones', exact: true }).click()
    console.info(`[lane-configuration-step] opened storage zones in ${Date.now() - startedAt}ms`)
  })
}

async function expectLaneStatus(page: Page, status: 'CONFIGURED' | 'UNCONFIGURED' | 'INACTIVE') {
  const summary = page.getByRole('region', { name: 'Lane configuration summary', exact: true })
  await expect(summary.getByText(status, { exact: true })).toBeVisible()
  await expect(page.getByLabel(`Configuration status: ${status}`, { exact: true })).toBeVisible()
}

async function expectCurrentRevision(page: Page, revision: number, costAndDuration: string) {
  const entry = page.getByRole('heading', { name: `Revision ${revision}`, exact: true }).locator('..').locator('..')
  await expect(entry.getByText('Current compatible effective cost', { exact: true })).toBeVisible()
  await expect(entry.getByText(costAndDuration, { exact: true })).toBeVisible()
}

async function expectUnavailableLaneCosts(summary: Locator) {
  for (const label of ['Current effective cost', 'Current journey duration']) {
    const fact = summary.getByText(label, { exact: true }).locator('..')
    await expect(fact.getByText('Unavailable', { exact: true })).toBeVisible()
  }
}

async function closeContext(context: BrowserContext) {
  try {
    await context.close()
  } catch (error) {
    if (error instanceof Error && /Target page, context or browser has been closed|Target\.disposeBrowserContext/.test(error.message)) return
    throw error
  }
}

function restartBackend() {
  execFileSync('docker', ['compose', '--project-name', process.env.STOCKRESCUE_TEST_PROJECT!, '--env-file', process.env.STOCKRESCUE_TEST_ENV_FILE!, 'restart', 'backend'], {
    cwd: repository, stdio: 'ignore', timeout: 90000,
  })
}

async function write(context: BrowserContext, path: string, data: unknown, expected: number, method = 'POST'): Promise<unknown> {
  let token = ''
  await expect.poll(async () => {
    const response = await context.request.get('/api/v1/auth/csrf')
    if (response.status() === 429) return false
    expect(response.status()).toBe(200)
    token = (await response.json() as { token: string }).token
    return true
  }, { timeout: 12000, intervals: [1100, 2100, 4100] }).toBe(true)
  let result: unknown
  await expect.poll(async () => {
    const response = await context.request.fetch(path, { method, headers: { 'X-CSRF-TOKEN': token }, data })
    if (response.status() === 429) return false
    expect(response.status()).toBe(expected)
    result = await response.json()
    return true
  }, { timeout: 12000, intervals: [1100, 2100, 4100] }).toBe(true)
  return result
}
