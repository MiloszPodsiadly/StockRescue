import { expect, test } from '@playwright/test'
import { randomUUID } from 'node:crypto'
import type { APIRequestContext, APIResponse, Browser, BrowserContext, Page } from '@playwright/test'
import { clickWhenAdmitted, submitCapturedWhenAdmitted } from './support/admission'

test('upload intent recovers the same server-accepted file after its response is lost and the page reloads', async ({ browser }) => {
  test.setTimeout(150000) // Keep the runner from closing the browser at the upload client's 120-second deadline.
  const owner = await createAccount(browser, 'upload-recovery')
  const suffix = randomUUID().replaceAll('-', '').slice(0, 8).toUpperCase()
  const organization = await write<{ id: string }>(owner.context.request, '/api/v1/organizations', {
    requestId: randomUUID(), name: `Upload recovery ${suffix}`,
  }, 201)
  await write(owner.context.request, '/api/v1/auth/active-organization', { organizationId: organization.id }, 200)
  const base = `/api/v1/organizations/${organization.id}`
  const source = await write<{ id: string }>(owner.context.request, `${base}/data-imports/sources`, {
    sourceKey: `recovery-${suffix.toLowerCase()}`, kind: 'SPREADSHEET', displayName: `Recovery source ${suffix}`,
  }, 201)
  const page = await owner.context.newPage()
  const filename = 'recovery-catalog.csv'
  const csv = `sku,name\nRECOVERY-${suffix},Recovery bread ${suffix}\n`
  const requestIds: string[] = []
  let originalRunId = ''
  try {
    await page.goto(`/organizations/${organization.id}/data-imports`)
    await expect(page.getByRole('heading', { name: 'Data imports', exact: true })).toBeVisible()
    await page.getByLabel('Import source').selectOption(source.id)
    await page.getByLabel('CSV file to upload', { exact: true }).setInputFiles({ name: filename, mimeType: 'text/csv', buffer: Buffer.from(csv, 'utf8') })
    const uploadPath = `${base}/data-imports/uploads`
    await page.route(url => url.pathname === uploadPath, async route => {
      if (route.request().method() !== 'POST') return route.continue()
      requestIds.push(route.request().headers()['idempotency-key'] ?? '')
      if (requestIds.length === 1) {
        const accepted = await route.fetch({ timeout: 30_000 })
        expect(accepted.status()).toBe(201)
        const body = await accepted.json() as { run: { runId: string } }
        originalRunId = body.run.runId
        await route.fulfill({ status: 502, contentType: 'application/json', body: JSON.stringify({ code: 'INTERNAL_ERROR' }) })
      } else await route.continue()
    })

    const ambiguousResponse = page.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname.endsWith('/data-imports/uploads'), { timeout: 30_000 })
    await page.getByRole('button', { name: 'Upload and inspect', exact: true }).click()
    expect((await ambiguousResponse).status(), `intercepted request keys: ${requestIds.length}`).toBe(502)
    await expect(page.getByRole('region', { name: 'Saved upload recovery', exact: true })).toBeVisible()
    const savedIntent = await page.evaluate(() => Object.entries(sessionStorage)
      .find(([key]) => key.startsWith('stockrescue.data-import-upload.v1.'))?.[1] ?? '')
    expect(savedIntent).toContain(requestIds[0])
    expect(savedIntent).not.toContain(filename)
    expect(savedIntent).not.toContain(csv)
    expect(requestIds[0]).toBeTruthy()

    await page.getByLabel('CSV file to upload', { exact: true }).setInputFiles({
      name: filename, mimeType: 'text/csv', buffer: Buffer.from(csv.replace(`RECOVERY-${suffix}`, `CHANGED-${suffix}`), 'utf8'),
    })
    await page.getByRole('button', { name: 'Check or resume saved upload', exact: true }).click()
    await expect(page.getByRole('alert')).toContainText('do not match the saved upload')
    expect(requestIds).toHaveLength(1)

    await page.reload()
    await expect(page.getByRole('region', { name: 'Saved upload recovery', exact: true })).toBeVisible()
    await page.getByLabel('CSV file to upload', { exact: true }).setInputFiles({ name: filename, mimeType: 'text/csv', buffer: Buffer.from(csv, 'utf8') })
    const replay = page.waitForResponse(response => response.request().method() === 'POST'
      && new URL(response.url()).pathname.endsWith('/data-imports/uploads'), { timeout: 30_000 })
    await page.getByRole('button', { name: 'Check or resume saved upload', exact: true }).click()
    const response = await replay
    expect(response.status()).toBe(200)
    const recovered = await response.json() as { run: { runId: string }, idempotentReplay: boolean }
    expect(recovered.idempotentReplay).toBe(true)
    expect(recovered.run.runId).toBe(originalRunId)
    expect(requestIds).toHaveLength(2)
    expect(requestIds[1]).toBe(requestIds[0])
    await expect(page.getByRole('heading', { name: 'Column mapping', exact: true, level: 3 })).toBeVisible({ timeout: 30000 })
    expect(new URL(page.url()).pathname).toContain(originalRunId)
    expect(await page.evaluate(() => Object.keys(sessionStorage)
      .some(key => key.startsWith('stockrescue.data-import-upload.v1.')))).toBe(false)

    const listed = await admitted(() => owner.context.request.get(`${base}/data-imports/runs?dataset=PRODUCTS&sourceId=${source.id}&offset=0&limit=25`), 200)
    const runs = await listed.json() as { items: { runId: string }[] }
    expect(runs.items.filter(run => run.runId === originalRunId)).toHaveLength(1)
    expect(runs.items).toHaveLength(1)
  } finally {
    if (!page.isClosed()) {
      await page.unrouteAll({ behavior: 'ignoreErrors' }).catch(() => undefined)
      await page.close().catch(() => undefined)
    }
    await owner.context.close().catch(() => undefined)
  }
})

test('owner reviews a UTF-8 product import through validation, exact preview and activation', async ({ page, context }) => {
  test.setTimeout(360000)
  await page.setViewportSize({ width: 390, height: 844 })

  const suffix = randomUUID().replaceAll('-', '').slice(0, 10).toUpperCase()
  const credentials = { email: `data-import-${suffix.toLowerCase()}@example.test`, password: 'real-import-owner-passphrase' }
  await postWithCsrf(context.request, '/api/v1/auth/sign-up', credentials, 202)
  await postWithCsrf(context.request, '/api/v1/auth/sign-in', credentials, 200)

  const organization = await write<{ id: string }>(context.request, '/api/v1/organizations', {
    requestId: randomUUID(), name: `Import cooperative ${suffix}`,
  }, 201)
  await write(context.request, '/api/v1/auth/active-organization', { organizationId: organization.id }, 200)
  const base = `/api/v1/organizations/${organization.id}`
  await page.goto(`/organizations/${organization.id}/data-imports`)
  await expect(page.getByRole('heading', { name: 'Data imports', exact: true })).toBeVisible()
  const openNavigation = page.getByRole('button', { name: 'Open workspace navigation', exact: true })
  await openNavigation.click()
  const mobileNavigation = page.getByRole('navigation', { name: 'Mobile workspace navigation', exact: true })
  await expect(mobileNavigation.getByRole('link', { name: 'Data imports', exact: true })).toHaveAttribute('aria-current', 'page')
  await page.keyboard.press('Escape')
  await expect(openNavigation).toBeFocused()
  await expect(page.getByText(/maximum .* rows .* columns .* UTF-8 CSV/)).toBeVisible()
  const sourceName = `Reviewed product register ${suffix}`
  await page.getByRole('button', { name: 'Register an import source', exact: true }).click()
  await page.getByLabel('Source key', { exact: true }).fill(`product-register-${suffix.toLowerCase()}`)
  await page.getByLabel('Display name', { exact: true }).fill(sourceName)
  await clickWhenAdmitted(page, page.getByRole('button', { name: 'Register source', exact: true }),
    page.getByRole('status').filter({ hasText: 'Import source registered.' }))
  await page.getByLabel('Import source').selectOption({ label: `${sourceName} · SPREADSHEET` })
  const sourceId = await page.getByLabel('Import source').inputValue()

  const sku = `IMPORT-${suffix}`
  const untrustedProductName = `Shelf stable bread ${suffix} <img src=x onerror=window.stockRescueImportXss=true>`
  const csv = [
    'sku,name,base_unit,date_marking_type,storage_category,category,classification_profile,classification_source_type,classification_evidence_reference,classification_reason,verified_unit,source_note',
    `${sku},${untrustedProductName},BOX,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,ORIGINAL_PACKAGE,package:${suffix},Reviewed original package label,EA,Keep for source audit`,
  ].join('\r\n')
  await page.getByLabel('CSV file to upload', { exact: true }).setInputFiles({
    name: 'reviewed-products.csv', mimeType: 'text/csv', buffer: Buffer.from(csv, 'utf8'),
  })
  await expect(page.getByText('reviewed-products.csv', { exact: false })).toBeVisible()
  await page.getByLabel('CSV delimiter').selectOption('COMMA')
  await uploadAndInspect(page)

  await expect(page.getByRole('heading', { name: 'Column mapping', exact: true, level: 3 })).toBeVisible({ timeout: 30000 })
  const checkpoints = page.getByRole('region', { name: 'Run checkpoints' })
  await expect(checkpoints.getByText('Ready to map')).toBeVisible()
  await expect(page.getByLabel('Canonical target').nth(0)).toHaveValue('sku')
  await expect(page.getByLabel('Canonical target').nth(1)).toHaveValue('name')
  await expect(page.getByLabel('Canonical target').nth(10)).toHaveValue('')
  await page.getByLabel('Canonical target').nth(10).selectOption('__ignore')
  await page.getByLabel('Canonical target').nth(11).selectOption('__ignore')
  await page.getByRole('button', { name: 'Save mapping', exact: true }).click()
  await expect(page.getByText('MAPPED', { exact: true })).toBeVisible()
  await expect(checkpoints.getByText('Ready to validate')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Validate import', exact: true })).toBeEnabled()

  await page.getByRole('button', { name: 'Validate import', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Validation issues', exact: true })).toBeVisible({ timeout: 95000 })
  await expect(page.getByText('QUANTITY_FORMAT_INVALID', { exact: true })).toBeVisible()
  await expect(checkpoints.getByText('Blocked by validation issues')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Create exact preview', exact: true })).toBeDisabled()
  await page.getByLabel('Canonical target').nth(2).selectOption('__ignore')
  await page.getByLabel('Canonical target').nth(10).selectOption('base_unit')
  await page.getByRole('button', { name: 'Save new mapping revision', exact: true }).click()
  await expect(page.getByText('MAPPED', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'Validate import', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Validation issues', exact: true })).toBeVisible({ timeout: 95000 })
  await expect(page.getByText('PRODUCT_OPERATOR_CONFIRMATION_REQUIRED', { exact: true })).toBeVisible()
  await expect(checkpoints.getByText('Ready to create')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Create exact preview', exact: true })).toBeEnabled()
  await page.getByRole('textbox', { name: 'Issue code', exact: true }).fill('PRODUCT_OPERATOR_CONFIRMATION_REQUIRED')
  await page.getByRole('combobox', { name: 'Severity', exact: true }).selectOption('WARNING')
  await page.getByRole('spinbutton', { name: 'Source row', exact: true }).fill('1')
  await page.getByRole('textbox', { name: 'Column key', exact: true }).fill('classification_profile')
  await page.getByRole('button', { name: 'Apply issue filters', exact: true }).click()
  const filteredIssue = page.getByRole('region', { name: 'Validation issues', exact: true })
    .getByRole('listitem').filter({ hasText: 'PRODUCT_OPERATOR_CONFIRMATION_REQUIRED' })
  await expect(filteredIssue).toContainText('row 1')
  const reportDownload = page.waitForEvent('download')
  await page.getByRole('button', { name: 'Download filtered CSV page', exact: true }).click()
  expect((await reportDownload).suggestedFilename()).toContain('issues.csv')

  await page.getByRole('button', { name: 'Create exact preview', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Review exact preview', exact: true })).toBeVisible({ timeout: 95000 })
  await expect(checkpoints.getByText('Exact preview available')).toBeVisible()
  await expect(checkpoints.getByText('Exact preview awaits review')).toBeVisible()
  const exactPreview = page.getByRole('region', { name: 'Review exact preview', exact: true })
  await expect(exactPreview.getByText(sku, { exact: true })).toBeVisible()
  await expect(exactPreview.locator('img')).toHaveCount(0)
  expect(await page.evaluate(() => (window as Window & { stockRescueImportXss?: boolean }).stockRescueImportXss ?? false)).toBe(false)
  await expect(exactPreview.getByText('1', { exact: true }).first()).toBeVisible()
  await page.getByLabel(/I reviewed the 1 warning/).check()
  await page.getByLabel(/I reviewed this exact preview digest/).check()
  await page.getByRole('button', { name: 'Confirm this preview', exact: true }).click()
  await expect(page.getByText('READY_TO_COMMIT', { exact: true })).toBeVisible({ timeout: 30000 })
  await page.reload()
  await expect(page.getByText('READY_TO_COMMIT', { exact: true })).toBeVisible()
  await expect(page.getByRole('region', { name: 'Run checkpoints' }).getByText('Ready for exact activation review')).toBeVisible()
  await expect(page.getByRole('region', { name: 'Saved scope and source' })).toContainText('mapping r2')
  await page.getByLabel(/I reviewed the confirmed manifest/).check()
  const runId = new URL(page.url()).pathname.split('/').at(-1)!
  let activationSaved = false
  await page.route(`**${base}/data-imports/runs/${runId}/activate`, async route => {
    if (route.request().method() === 'POST' && !activationSaved) {
      activationSaved = true
      const response = await route.fetch()
      expect(response.status()).toBe(201)
      await route.abort('connectionreset')
    } else await route.continue()
  })
  await page.getByRole('button', { name: 'Activate confirmed import', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Activation response could not be confirmed', exact: true })).toBeVisible({ timeout: 95000 })
  await page.unroute(`**${base}/data-imports/runs/${runId}/activate`)
  await page.reload()
  await expect(page.getByRole('heading', { name: 'Committed business outcome', exact: true })).toBeVisible({ timeout: 95000 })
  await expect(page.getByText('READY_TO_COMMIT', { exact: true })).toHaveCount(0)
  await page.getByRole('button', { name: 'Recover saved activation outcome', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Kafka event delivery', exact: true })).toBeVisible({ timeout: 30000 })
  await expect(page.getByText('createdCount', { exact: true })).toBeVisible()
  await expect(page.getByText('auditEntryId', { exact: true })).toBeVisible()
  await expect(page.getByText('manifestId', { exact: true })).toBeVisible()
  await expect(page.getByRole('region', { name: 'Committed business outcome', exact: true }).getByRole('status'))
    .toContainText('saved activation outcome')
  const viewport = await page.evaluate(() => ({
    innerWidth,
    scrollWidth: document.documentElement.scrollWidth,
    overflow: Array.from(document.querySelectorAll<HTMLElement>('*')).map(element => {
      const bounds = element.getBoundingClientRect()
      return { tag: element.tagName, id: element.id, className: element.getAttribute('class'), text: element.textContent?.trim().slice(0, 60), left: bounds.left, right: bounds.right }
    }).filter(element => element.left < 0 || element.right > innerWidth).slice(0, 8),
  }))
  expect(viewport.scrollWidth, JSON.stringify(viewport)).toBeLessThanOrEqual(viewport.innerWidth)
  expect(await page.evaluate(() => [...Object.keys(localStorage), ...Object.keys(sessionStorage)]
    .some(key => `${key}=${localStorage.getItem(key) ?? sessionStorage.getItem(key) ?? ''}`.includes('Shelf stable bread')))).toBe(false)

  const duplicateUploadPath = `${base}/data-imports/uploads?sourceId=${sourceId}&dataset=PRODUCTS&filename=equivalent-reformatted.csv&delimiter=COMMA`
  const csrf = await admitted(() => context.request.get('/api/v1/auth/csrf'), 200)
  const { token } = await csrf.json() as { token: string }
  const duplicateUpload = await admitted(() => context.request.post(duplicateUploadPath, {
    headers: { 'X-CSRF-TOKEN': token, 'Idempotency-Key': randomUUID(), 'Content-Type': 'text/csv' },
    data: Buffer.from(csv.replace('Keep for source audit', 'Formatting-only source note'), 'utf8'),
  }), 201)
  const duplicateUploadResult = await duplicateUpload.json() as { run: { runId: string } }
  const duplicateRunId = duplicateUploadResult.run.runId
  const duplicateColumns = [
    { sourceColumn: 'sku', targetField: 'sku', ignored: false },
    { sourceColumn: 'name', targetField: 'name', ignored: false },
    { sourceColumn: 'base_unit', targetField: '', ignored: true },
    { sourceColumn: 'date_marking_type', targetField: 'date_marking_type', ignored: false },
    { sourceColumn: 'storage_category', targetField: 'storage_category', ignored: false },
    { sourceColumn: 'category', targetField: 'category', ignored: false },
    { sourceColumn: 'classification_profile', targetField: 'classification_profile', ignored: false },
    { sourceColumn: 'classification_source_type', targetField: 'classification_source_type', ignored: false },
    { sourceColumn: 'classification_evidence_reference', targetField: 'classification_evidence_reference', ignored: false },
    { sourceColumn: 'classification_reason', targetField: 'classification_reason', ignored: false },
    { sourceColumn: 'verified_unit', targetField: 'base_unit', ignored: false },
    { sourceColumn: 'source_note', targetField: '', ignored: true },
  ]
  const duplicateRunPath = `${base}/data-imports/runs/${duplicateRunId}`
  await write(context.request, `${duplicateRunPath}/mapping`, { columns: duplicateColumns, dateFormat: 'NONE', quantityFormat: 'NONE' }, 200)
  await write(context.request, `${duplicateRunPath}/mapping`, { columns: duplicateColumns, dateFormat: 'NONE', quantityFormat: 'NONE' }, 200)
  const duplicateValidation = await write<{ blockingCount: number }>(context.request, `${duplicateRunPath}/validation`, {}, 200)
  expect(duplicateValidation.blockingCount).toBe(0)
  const duplicatePreview = await write<{ previewSha256: string }>(context.request, `${duplicateRunPath}/preview`, {}, 201)
  await write(context.request, `${duplicateRunPath}/preview/confirm`, {
    previewSha256: duplicatePreview.previewSha256, acknowledgeWarnings: true,
  }, 200)
  const duplicateReady = await admitted(() => context.request.get(duplicateRunPath), 200)
  const duplicateReadyRun = await duplicateReady.json() as { version: number, previewManifestId: string, previewSha256: string }
  const duplicateActivation = await write<{ status: string, idempotentReplay: boolean }>(context.request,
    `${duplicateRunPath}/activate`, {
      manifestId: duplicateReadyRun.previewManifestId,
      expectedPreviewSha256: duplicateReadyRun.previewSha256,
      expectedRunVersion: duplicateReadyRun.version,
    }, 200)
  expect(duplicateActivation.status).toBe('DUPLICATE')
  expect(duplicateActivation.idempotentReplay).toBe(false)
  await page.goto(`/organizations/${organization.id}/data-imports/runs/${duplicateRunId}`)
  await expect(page.getByRole('heading', { name: 'Equivalent import already activated', exact: true })).toBeVisible()
  await expect(page.getByRole('link', { name: 'Open original activated run', exact: true }))
    .toHaveAttribute('href', `/organizations/${organization.id}/data-imports/runs/${runId}`)
})

test('operators import, configure and open a complete store from the browser with safe recovery gates', async ({ browser }) => {
  test.setTimeout(360000)
  const owner = await createAccount(browser, 'owner')
  const approver = await createAccount(browser, 'approver')
  const suffix = randomUUID().replaceAll('-', '').slice(0, 8).toUpperCase()
  const organization = await write<{ id: string }>(owner.context.request, '/api/v1/organizations', {
    requestId: randomUUID(), name: `Browser import cooperative ${suffix}`,
  }, 201)
  await write(owner.context.request, '/api/v1/auth/active-organization', { organizationId: organization.id }, 200)
  const base = `/api/v1/organizations/${organization.id}`
  const page = await owner.context.newPage()
  const approverPage = await approver.context.newPage()
  await page.setViewportSize({ width: 390, height: 844 })
  let memberId = ''
  let storeId = ''
  try {
    const sourceName = `Browser source ${suffix}`
    await page.goto(`${base.replace('/api/v1', '')}/data-imports`)
    await expect(page.getByRole('heading', { name: 'Data imports', exact: true })).toBeVisible()
    await page.getByRole('button', { name: 'Register an import source', exact: true }).click()
    await page.getByLabel('Source key', { exact: true }).fill(`browser-${suffix.toLowerCase()}`)
    await page.getByLabel('Display name', { exact: true }).fill(sourceName)
    await clickWhenAdmitted(page, page.getByRole('button', { name: 'Register source', exact: true }),
      page.getByRole('status').filter({ hasText: 'Import source registered.' }))
    await page.getByLabel('Import source').selectOption({ label: `${sourceName} · SPREADSHEET` })

    const storeCode = `IMP-${suffix}`
    const storeName = `Imported shop ${suffix}`
    const storesCsv = [
      'external_store_id,code,name,timezone,address_line1,city,postal_code,country_code',
      `source-store-${suffix},${storeCode},${storeName},Europe/Warsaw,1 Market Street,Sampletown,00-001,PL`,
    ].join('\r\n')
    const storeRun = await prepareImport(page, organization.id, 'STORES', sourceName, 'stores.csv', storesCsv)
    await activateImport(page, base, storeRun)
    const listedStores = await admitted(() => owner.context.request.get(`${base}/stores?state=ACTIVE&q=${storeCode}&offset=0&limit=25`), 200)
    const importedStore = (await listedStores.json() as { items: { id: string, code: string }[] }).items.find(item => item.code === storeCode)
    expect(importedStore).toBeDefined()
    storeId = importedStore!.id

    const zoneName = `Ambient stockroom ${suffix}`
    const locationOne = `A-${suffix.slice(0, 4)}`
    const locationTwo = `B-${suffix.slice(0, 4)}`
    await page.goto(`/organizations/${organization.id}/stores/${storeId}/storage-zones`)
    await expect(page.getByRole('heading', { name: 'Storage zones', exact: true })).toBeVisible()
    await page.getByLabel('Zone name', { exact: true }).fill(zoneName)
    await page.getByLabel('Temperature class', { exact: true }).selectOption('AMBIENT')
    await page.getByRole('button', { name: 'Create zone', exact: true }).click()
    await expect(page.getByRole('status').filter({ hasText: 'Storage zone configuration saved.' })).toBeVisible()
    await createLocation(page, organization.id, storeId, locationOne, `Primary shelf ${suffix}`, zoneName)
    await createLocation(page, organization.id, storeId, locationTwo, `Reserve shelf ${suffix}`, zoneName)

    const scopedSourceName = `Imported store source ${suffix}`
    await write<{ id: string }>(owner.context.request, `${base}/data-imports/sources`, {
      sourceKey: `store-${suffix.toLowerCase()}`, kind: 'SPREADSHEET', displayName: scopedSourceName, storeId,
    }, 201)

    const sku = `BREAD-${suffix}`
    const productName = `Shelf stable bread ${suffix}`
    const productCsv = [
      'sku,name,base_unit,date_marking_type,storage_category,category,classification_profile,classification_source_type,classification_evidence_reference,classification_reason',
      `${sku},${productName},EA,BEST_BEFORE,AMBIENT,BAKERY,PACKAGED_SHELF_STABLE_DRY_BAKERY,ORIGINAL_PACKAGE,package:${suffix},Reviewed original package label`,
    ].join('\r\n')
    const productRun = await prepareImport(page, organization.id, 'PRODUCTS', sourceName, 'products.csv', productCsv)
    await activateImport(page, base, productRun)

    await page.goto(`/organizations/${organization.id}/catalog`)
    await page.getByLabel('Search SKU, name or GTIN').fill(sku)
    await page.getByRole('button', { name: 'Search catalog', exact: true }).click()
    await page.getByRole('link', { name: productName, exact: true }).click()
    await expect(page.getByRole('heading', { name: productName, exact: true })).toBeVisible()
    await confirmProductClassification(page)

    const lotCode = `LOT-${suffix}`
    const dateLabel = localDateAt(new Date(Date.now() + 300 * 86400000))
    const lotCsv = [
      'sku,manufacturer_lot,date_label,date_precision,date_marking_type,provenance,identity_state,manufacturer_identity_key,manufacturer_source,manufacturer_reference,manufacturer_verified,date_source,date_reference,supplier_name,supplier_reference,source_evidence_reference',
      `${sku},${lotCode},${dateLabel},DAY,BEST_BEFORE,Reviewed manufacturer register,CONFIRMED,registry:${suffix},Manufacturer registry,registry:${suffix},true,Original package label,expiry-panel,Synthetic Supplier,delivery-${suffix},lot-row-${suffix}`,
    ].join('\r\n')
    const lotRun = await prepareImport(page, organization.id, 'LOTS', scopedSourceName, 'lots.csv', lotCsv, storeId)
    await activateImport(page, base, lotRun)

    await page.goto(`/organizations/${organization.id}/catalog`)
    await page.getByLabel('Search SKU, name or GTIN').fill(sku)
    await page.getByRole('button', { name: 'Search catalog', exact: true }).click()
    await page.getByRole('link', { name: productName, exact: true }).click()
    await page.getByRole('link', { name: lotCode, exact: true }).click()
    const lotId = new URL(page.url()).pathname.split('/').at(-1)!
    await recordLotSafetyEvidence(page, suffix, 'initial')
    await recordPolicyReview(page, suffix)

    const dates = cutoverDates()
    const salesCsv = [
      'store,sku,local_date,sold_quantity,source_reference',
      `${storeCode},${sku},${dates.historyDate},7,sales-${suffix}`,
    ].join('\r\n')
    const salesRun = await prepareImport(page, organization.id, 'DAILY_SALES', scopedSourceName, 'sales.csv', salesCsv, storeId)
    await activateImport(page, base, salesRun)
    await expect(page.getByText('observationCount', { exact: true })).toBeVisible()
    const availabilityCsv = [
      'store,sku,local_date,in_stock_flag,source_reference',
      `${storeCode},${sku},${dates.historyDate},true,availability-${suffix}`,
    ].join('\r\n')
    const availabilityRun = await prepareImport(page, organization.id, 'AVAILABILITY', scopedSourceName, 'availability.csv', availabilityCsv, storeId)
    await activateImport(page, base, availabilityRun)
    await expect(page.getByText('observationCount', { exact: true })).toBeVisible()

    const invite = await inviteStoreApprover(owner, approver, page, approverPage, organization.id)
    memberId = invite.membershipId
    const grant = await grantStoreRole(owner.context.request, organization.id, invite.membership, storeId)
    expect(grant.grants.some(item => item.storeId === storeId && item.role === 'STORE_MANAGER')).toBe(true)

    const staleOpening = await prepareImport(page, organization.id, 'OPENING_STOCK', scopedSourceName, 'stale-opening.csv',
      openingRows(storeCode, sku, lotCode, locationOne, locationTwo, dates.localDate, `${suffix}-STALE`, 100),
      storeId, { date: dates.localDate, cutoverAt: dates.cutoverAt, evidenceReference: `reviewed-count-${suffix}` })
    const ownerRunBeforeApproval = await admitted(() => owner.context.request.get(`${base}/data-imports/runs/${staleOpening.runId}`), 200)
    expect((await ownerRunBeforeApproval.json() as { allowedActions: string[] }).allowedActions).not.toContain('APPROVE_CUTOVER')
    await expect(page.getByRole('button', { name: 'Approve opening cutover', exact: true })).toHaveCount(0)
    await approveOpening(approverPage, organization.id, staleOpening.runId)
    const activationConsent = approverPage.getByLabel(/I reviewed the confirmed manifest/)
    await activationConsent.check()
    await expect(activationConsent).toBeChecked()
    const staleRunResponse = await admitted(() => approver.context.request.get(`${base}/data-imports/runs/${staleOpening.runId}`), 200)
    const staleRunView = await staleRunResponse.json() as {
      previewManifestId: string, previewSha256: string, version: number, countManifestId: string, approvalId: string,
    }
    let activationRequests = 0
    approverPage.on('request', request => {
      if (request.url().endsWith(`/data-imports/runs/${staleOpening.runId}/activate`) && request.method() === 'POST') {
        activationRequests++
      }
    })
    await changeStoreRole(owner.context.request, organization.id, memberId, storeId, 'INVENTORY_OPERATOR')
    await approverPage.bringToFront()
    const revokedActivation = approverPage.waitForResponse(response => response.url().endsWith(`/data-imports/runs/${staleOpening.runId}/activate`)
      && response.request().method() === 'POST')
    await approverPage.getByRole('button', { name: 'Activate confirmed import', exact: true }).click()
    expect((await revokedActivation).status()).toBe(403)
    await expect(activationConsent).toHaveCount(0)
    await expect(approverPage.getByText('This account cannot activate the saved run.', { exact: false })).toBeVisible()
    expect(activationRequests).toBe(1)

    await changeStoreRole(owner.context.request, organization.id, memberId, storeId, 'STORE_MANAGER')
    await approverPage.reload()
    await expect(activationConsent).toBeVisible()
    await expect(activationConsent).not.toBeChecked()
    await expect(approverPage.getByRole('button', { name: 'Activate confirmed import', exact: true })).toBeDisabled()
    expect(activationRequests).toBe(1)

    await page.goto(`/organizations/${organization.id}/catalog/lots/${lotId}`)
    await recordLotSafetyEvidence(page, suffix, 'revised')
    await approverPage.goto(`/organizations/${organization.id}/data-imports/runs/${staleOpening.runId}`)
    await approverPage.getByLabel(/I reviewed the confirmed manifest/).check()
    const staleResponse = approverPage.waitForResponse(response => response.url().endsWith(`/data-imports/runs/${staleOpening.runId}/activate`)
      && response.request().method() === 'POST')
    await approverPage.getByRole('button', { name: 'Activate confirmed import', exact: true }).click()
    const staleActivationResponse = await staleResponse
    expect(staleActivationResponse.status()).toBe(409)
    expect(staleActivationResponse.request().postDataJSON()).toMatchObject({
      expectedPreviewSha256: staleRunView.previewSha256, expectedRunVersion: staleRunView.version,
      manifestId: staleRunView.previewManifestId, countManifestId: staleRunView.countManifestId, approvalId: staleRunView.approvalId,
    })
    await expect(approverPage.getByText('Check the durable run status before any retry.', { exact: false })).toBeVisible()
    await expect(approverPage.getByText('READY_TO_COMMIT', { exact: true })).toBeVisible()
    await approverPage.getByLabel('I confirm that this run should be aborted before activation.').check()
    const staleAbort = approverPage.waitForResponse(response => response.url().endsWith(`/data-imports/runs/${staleOpening.runId}/abort`)
      && response.request().method() === 'POST')
    await approverPage.getByRole('button', { name: 'Abort import run', exact: true }).click()
    expect((await staleAbort).status()).toBe(200)
    await expect(approverPage.getByText('ABORTED', { exact: true })).toBeVisible()

    const openingCsv = openingRows(storeCode, sku, lotCode, locationOne, locationTwo, dates.localDate, suffix, 100)
    const openingRun = await prepareImport(page, organization.id, 'OPENING_STOCK', scopedSourceName, 'opening.csv', openingCsv,
      storeId, { date: dates.localDate, cutoverAt: dates.cutoverAt, evidenceReference: `physical-count-${suffix}` })
    await approveOpening(approverPage, organization.id, openingRun.runId)
    await page.goto(`/organizations/${organization.id}/data-imports/runs/${openingRun.runId}`)
    await expect(page.getByText('READY_TO_COMMIT', { exact: true })).toBeVisible()
    await activateImport(approverPage, base, openingRun, 'RECONCILED')
    await page.goto(`/organizations/${organization.id}/data-imports/runs/${openingRun.runId}`)
    await expect(page.getByRole('heading', { name: 'Committed business outcome', exact: true })).toBeVisible()

    await page.getByRole('link', { name: 'Refresh actual canonical inventory', exact: true }).click()
    await expect(page.getByRole('heading', { name: 'Inventory', exact: true })).toBeVisible()
    const positivePosition = page.getByRole('row').filter({ hasText: locationOne })
    const zeroPosition = page.getByRole('row').filter({ hasText: locationTwo })
    await expect(positivePosition).toContainText('100 EA')
    await expect(zeroPosition).toContainText('0 EA')
    await positivePosition.getByRole('button', { name: 'Review position' }).click()
    await expect(page.getByRole('region', { name: 'Selected inventory position' })).toContainText('On hand')
    await expect(page.getByRole('region', { name: 'Selected inventory position' })).toContainText('100 EA')

    const recoveredOutcome = await admitted(() => owner.context.request.get(
      `${base}/data-imports/runs/${openingRun.runId}/activation-outcome`), 200)
    const savedOutcome = await recoveredOutcome.json() as { idempotentReplay: boolean }
    expect(savedOutcome.idempotentReplay).toBe(false)

    const equivalentOpeningCsv = [
      'store,sku,lot,storage_location,quantity,as_of_date,source_reference',
      `${storeCode},${sku},${lotCode},${locationTwo},0,${dates.localDate},count-${suffix}-zero`,
      `${storeCode},${sku},${lotCode},${locationOne},100,${dates.localDate},count-${suffix}-positive`,
    ].join('\r\n')
    const equivalentOpening = await prepareImport(page, organization.id, 'OPENING_STOCK', scopedSourceName,
      'reordered-opening.csv', equivalentOpeningCsv, storeId,
      { date: dates.localDate, cutoverAt: dates.cutoverAt, evidenceReference: `physical-count-${suffix}` })
    await approveOpening(approverPage, organization.id, equivalentOpening.runId)
    await approverPage.goto(`/organizations/${organization.id}/data-imports/runs/${equivalentOpening.runId}`)
    await approverPage.getByLabel(/I reviewed the confirmed manifest/).check()
    const equivalentActivation = approverPage.waitForResponse(response =>
      response.url().endsWith(`/data-imports/runs/${equivalentOpening.runId}/activate`)
        && response.request().method() === 'POST')
    await approverPage.getByRole('button', { name: 'Activate confirmed import', exact: true }).click()
    const equivalentActivationResponse = await equivalentActivation
    expect(equivalentActivationResponse.status()).toBe(200)
    expect(await equivalentActivationResponse.json()).toMatchObject({
      status: 'DUPLICATE', idempotentReplay: false,
    })
    const equivalentStatus = await admitted(() => owner.context.request.get(
      `${base}/data-imports/runs/${equivalentOpening.runId}`), 200)
    expect((await equivalentStatus.json() as { status: string, duplicateOfRunId: string })).toMatchObject({
      status: 'DUPLICATE', duplicateOfRunId: openingRun.runId,
    })
    await page.goto(`/organizations/${organization.id}/stores/${storeId}/inventory`)
    await expect(page.getByRole('heading', { name: 'Inventory', exact: true })).toBeVisible()
    const preservedPosition = page.getByRole('row').filter({ hasText: locationOne })
    await expect(preservedPosition).toContainText('100 EA')
    await preservedPosition.getByRole('button', { name: 'Review position' }).click()
    const operations = page.getByRole('region', { name: 'Inventory operations' })
    await operations.getByLabel('Operation').selectOption('sale')
    await operations.getByLabel('Quantity (EA)').fill('5')
    await operations.getByLabel('Reason', { exact: true }).fill('Record a verified sale after opening cutover')
    await operations.getByLabel('Evidence link or source reference').fill(`sale:${suffix}`)
    await operations.getByLabel(/I reviewed this position, quantity, reason and evidence reference/).check()
    await operations.getByRole('button', { name: 'Record manual sale', exact: true }).click()
    const saleRecovery = page.getByRole('region', { name: 'Recover pending operation' })
    await expect(saleRecovery).toBeVisible()
    await saleRecovery.getByRole('button', { name: 'Inspect saved request' }).click()
    await expect(saleRecovery.getByRole('status')).toContainText('committed successfully')
    await saleRecovery.getByRole('button', { name: 'Acknowledge saved result' }).click()
    await expect(saleRecovery).toHaveCount(0)
    await expect(preservedPosition).toContainText('95 EA')
    await expect(page.getByRole('region', { name: 'Selected inventory position' })).toContainText('95 EA')
    await expect(page.getByRole('region', { name: 'Movement history' })).toContainText('SALE')

    const openingStatus = await admitted(() => owner.context.request.get(`${base}/data-imports/runs/${openingRun.runId}`), 200)
    expect((await openingStatus.json() as { status: string }).status).toBe('RECONCILED')

    const membersResponse = await admitted(() => owner.context.request.get(`${base}/members`), 200)
    const members = await membersResponse.json() as { items: { id: string, userId: string, version: number, grants: { storeId: string, version: number }[] }[] }
    const currentMember = members.items.find(item => item.id === memberId)!
    const currentGrant = currentMember.grants.find(item => item.storeId === storeId)!
    await write(owner.context.request, `${base}/members/${memberId}/store-grants/${storeId}`, {
      memberVersion: currentMember.version, grantVersion: currentGrant.version,
      reason: 'Remove the temporary opening reviewer assignment',
    }, 200, 'DELETE')
    await approverPage.goto(`/organizations/${organization.id}/data-imports/runs/${openingRun.runId}`)
    await expect(approverPage.getByRole('heading', { name: 'Import run unavailable', exact: true })).toBeVisible()
    expect((await owner.context.request.get(`${base}/data-imports/runs/${openingRun.runId}`)).status()).toBe(200)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true)

    await page.goto(`/organizations/${organization.id}/data-imports`)
    await expect(page.getByRole('heading', { name: 'Data imports', exact: true })).toBeVisible({ timeout: 30000 })
    await expect(page.getByRole('heading', { name: 'Import runs', exact: true })).toBeVisible({ timeout: 30000 })
    const runsRegion = page.getByRole('region', { name: 'Import runs', exact: true })
    const typeFilter = runsRegion.locator('label').filter({ hasText: /^Type/ }).locator('select')
    await expect(typeFilter).toHaveCount(1, { timeout: 30000 })
    await typeFilter.selectOption('OPENING_STOCK', { timeout: 10000 })
    await expect(typeFilter).toHaveValue('OPENING_STOCK', { timeout: 5000 })
    const statusFilter = runsRegion.locator('label').filter({ hasText: /^Status/ }).locator('select')
    await expect(statusFilter).toHaveCount(1, { timeout: 30000 })
    await statusFilter.selectOption('RECONCILED', { timeout: 10000 })
    await expect(statusFilter).toHaveValue('RECONCILED', { timeout: 5000 })
    await expect(page.getByRole('link', { name: /Physical opening count.*opening\.csv/ })).toBeVisible({ timeout: 10000 })
  } finally {
    await owner.context.close()
    await approver.context.close()
  }
})

async function createAccount(browser: Browser, label: string) {
  const context = await browser.newContext()
  const email = `data-import-${label}-${randomUUID()}@example.test`
  const credentials = { email, password: 'real-import-owner-passphrase' }
  await postWithCsrf(context.request, '/api/v1/auth/sign-up', credentials, 202)
  await postWithCsrf(context.request, '/api/v1/auth/sign-in', credentials, 200)
  const me = await admitted(() => context.request.get('/api/v1/auth/me'), 200)
  return { context, email, id: (await me.json() as { id: string }).id }
}

async function prepareImport(page: Page, organizationId: string, dataset: string, sourceName: string, filename: string,
  csv: string, storeId?: string, opening?: { date: string, cutoverAt: string, evidenceReference: string }) {
  await page.goto(`/organizations/${organizationId}/data-imports`)
  await page.getByLabel('Import type').selectOption(dataset)
  if (storeId) await page.getByLabel('Authorized active store', { exact: true }).selectOption(storeId)
  await page.getByLabel('Import source').selectOption({ label: `${sourceName} · SPREADSHEET` })
  await page.getByLabel('CSV file to upload', { exact: true }).setInputFiles({ name: filename, mimeType: 'text/csv', buffer: Buffer.from(csv, 'utf8') })
  await page.getByLabel('CSV delimiter').selectOption('COMMA')
  await uploadAndInspect(page)
  await expect(page.getByRole('heading', { name: 'Column mapping', exact: true, level: 3 })).toBeVisible({ timeout: 30000 })
  const dateFormat = page.locator('label').filter({ hasText: 'Date format' }).locator('select')
  if (['LOTS', 'DAILY_SALES', 'AVAILABILITY', 'OPENING_STOCK'].includes(dataset)) {
    await expect(dateFormat).toHaveCount(1)
    await dateFormat.selectOption('ISO_8601')
    await expect(dateFormat).toHaveValue('ISO_8601')
  }
  const quantityFormat = page.locator('label').filter({ hasText: 'Quantity format' }).locator('select')
  if (['DAILY_SALES', 'OPENING_STOCK'].includes(dataset)) {
    await expect(quantityFormat).toHaveCount(1)
    await quantityFormat.selectOption('INTEGER_EA')
    await expect(quantityFormat).toHaveValue('INTEGER_EA')
  }
  const saveMapping = page.getByRole('button', { name: 'Save mapping', exact: true })
  await expect(saveMapping).toBeEnabled({ timeout: 10000 })
  await saveMapping.click()
  await expect(page.getByText('MAPPED', { exact: true })).toBeVisible()
  await page.getByRole('button', { name: 'Validate import', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Validation issues', exact: true })).toBeVisible({ timeout: 95000 })
  if (opening) {
    await page.getByLabel('Evidence reference', { exact: true }).fill(opening.evidenceReference)
    await page.getByLabel('Cutover instant with explicit offset').fill(opening.cutoverAt)
  }
  await expect(page.getByRole('button', { name: 'Create exact preview', exact: true })).toBeEnabled({ timeout: 95000 })
  await page.getByRole('button', { name: 'Create exact preview', exact: true }).click()
  await expect(page.getByRole('heading', { name: 'Review exact preview', exact: true })).toBeVisible({ timeout: 95000 })
  const warningAcknowledgement = page.getByRole('checkbox', {
    name: /I reviewed the \d+ warning\(s\) attached to this exact preview\./,
  })
  const exactAcknowledgement = page.getByLabel(/I reviewed this exact preview digest/)
  await exactAcknowledgement.check({ timeout: 10000 })
  await expect(exactAcknowledgement).toBeChecked({ timeout: 5000 })
  if (await warningAcknowledgement.count() > 0) {
    await expect(warningAcknowledgement).not.toBeChecked({ timeout: 5000 })
    await warningAcknowledgement.focus()
    await warningAcknowledgement.press('Space')
    await expect(warningAcknowledgement).toBeChecked({ timeout: 5000 })
  }
  const confirmPreview = page.getByRole('button', { name: 'Confirm this preview', exact: true })
  const confirmationDebug = await page.locator('main').evaluate(element => {
    const main = element as HTMLElement
    return Array.from(main.querySelectorAll<HTMLInputElement>('input[type="checkbox"]')).map(input => ({
      checked: input.checked, label: input.closest('label')?.innerText,
    }))
  })
  await expect(confirmPreview, `Preview confirmation is disabled: ${JSON.stringify(confirmationDebug)}`).toBeEnabled({ timeout: 10000 })
  await confirmPreview.click({ timeout: 10000 })
  const expectedStatus = dataset === 'OPENING_STOCK' ? 'PREVIEWED' : 'READY_TO_COMMIT'
  await expect(page.getByText(expectedStatus, { exact: true })).toBeVisible({ timeout: 30000 })
  return { runId: new URL(page.url()).pathname.split('/').at(-1)!, dataset }
}

async function uploadAndInspect(page: Page) {
  const response = page.waitForResponse(candidate => candidate.request().method() === 'POST'
    && new URL(candidate.url()).pathname.endsWith('/data-imports/uploads'))
  await page.getByRole('button', { name: 'Upload and inspect', exact: true }).click()
  const result = await response
  const detail = result.ok() ? '' : await result.text()
  expect(result.status(), `CSV upload returned ${result.status()}: ${detail}`).toBe(201)
}

async function activateImport(page: Page, base: string, run: { runId: string, dataset: string }, status = 'COMMITTED') {
  await page.getByLabel(/I reviewed the confirmed manifest/).check()
  const activation = page.waitForResponse(response => response.url().endsWith(`/data-imports/runs/${run.runId}/activate`)
    && response.request().method() === 'POST')
  await page.getByRole('button', { name: 'Activate confirmed import', exact: true }).click()
  const activated = await activation
  const activationDetail = activated.ok() ? '' : await activated.text()
  expect(activated.status(), `Import activation returned ${activated.status()}: ${activationDetail}`).toBe(201)
  await expect(page.locator('main header').getByText(status, { exact: true })).toBeVisible({ timeout: 95000 })
  if (status !== 'RECONCILED') await expect(page.getByRole('heading', { name: 'Committed business outcome', exact: true })).toBeVisible()
  const saved = await page.request.get(`${base}/data-imports/runs/${run.runId}`)
  expect(saved.status()).toBe(200)
}

async function createLocation(page: Page, organizationId: string, storeId: string, code: string, name: string, zoneName: string) {
  await page.goto(`/organizations/${organizationId}/stores/${storeId}/storage-locations`)
  await page.getByRole('button', { name: 'Create storage location', exact: true }).click()
  const form = page.getByRole('form', { name: 'Create storage location', exact: true })
  await form.getByLabel('Location code', { exact: true }).fill(code)
  await form.getByLabel('Location name', { exact: true }).fill(name)
  await form.getByLabel('Location zone', { exact: true }).selectOption({ label: `${zoneName} · AMBIENT` })
  await submitCapturedWhenAdmitted(page, form, 'Save storage location', page.getByRole('heading', { name: `${code} · ${name}`, exact: true }))
}

async function confirmProductClassification(page: Page) {
  await page.getByRole('button', { name: 'Confirm product classification', exact: true }).click()
  const form = page.getByRole('form', { name: 'Confirm product safety attributes', exact: true })
  await form.getByLabel('Product category from the reviewed source').selectOption('BAKERY')
  await form.getByLabel('Declared temperature class from the reviewed source').selectOption('AMBIENT')
  await form.getByLabel('Product profile from the reviewed source').selectOption('PACKAGED_SHELF_STABLE_DRY_BAKERY')
  await form.getByLabel('Source type').selectOption('ORIGINAL_PACKAGE')
  await form.getByLabel('Source reference').fill('package:imported-product-label')
  await form.getByLabel('Reason for this confirmation').fill('Reviewed the original package category and storage label')
  await form.getByLabel(/I inspected the cited source/).check()
  await submitCapturedWhenAdmitted(page, form, 'Save product evidence', page.getByText('The cited source was recorded against the current product version.', { exact: false }))
}

async function recordLotSafetyEvidence(page: Page, suffix: string, revision: string) {
  await page.getByRole('button', { name: 'Record safety notice', exact: true }).click()
  const form = page.getByRole('form', { name: 'Record safety status evidence', exact: true })
  await form.getByLabel('Recall evidence', { exact: true }).selectOption('NOT_REPORTED')
  await form.getByLabel('Damage evidence', { exact: true }).selectOption('NOT_REPORTED')
  await form.getByLabel('Safety notice source', { exact: true }).fill('Reviewed supplier safety statement')
  await form.getByLabel('Safety notice reference', { exact: true }).fill(`supplier-safety-${suffix}-${revision}`)
  await form.getByLabel('Reason for safety evidence').fill(`Reviewed the current supplier statement (${revision})`)
  await form.getByLabel('I reviewed the notice and confirm this safety evidence. Recall and damage blocks remain recorded.').check()
  await submitCapturedWhenAdmitted(page, form, 'Save safety status evidence', page.getByRole('region', { name: 'Lot evidence history' }).getByText(/Safety status evidence/))
}

async function recordPolicyReview(page: Page, suffix: string) {
  await page.getByRole('button', { name: 'Record policy review', exact: true }).click()
  const form = page.getByRole('form', { name: 'Record policy review evidence', exact: true })
  await form.getByLabel('Policy review source', { exact: true }).fill('Reviewed bakery handling policy')
  await form.getByLabel('Policy review document reference', { exact: true }).fill(`policy-review-${suffix}`)
  await form.getByLabel('Reason for policy review').fill('Recorded the current source-attributed handling review')
  await form.getByLabel('I confirm this records source-attributed review history and does not change the built-in safety rules.').check()
  await submitCapturedWhenAdmitted(page, form, 'Save policy review', page.getByRole('heading', { name: 'Policy version 1', exact: true }))
}

async function inviteStoreApprover(owner: { context: BrowserContext, email: string }, approver: { context: BrowserContext, email: string, id: string },
  ownerPage: Page, approverPage: Page, organizationId: string) {
  await ownerPage.goto(`/organizations/${organizationId}/members`)
  await ownerPage.getByLabel('Recipient email').fill(approver.email)
  await ownerPage.getByLabel('Reason for invitation').fill('Independent physical-count approval assignment')
  await clickWhenAdmitted(ownerPage, ownerPage.getByRole('button', { name: 'Create private invitation', exact: true }),
    ownerPage.getByText('Invitation created. It has not been emailed.', { exact: false }))
  const privateLink = await ownerPage.getByLabel('Private invitation link').inputValue()
  await approverPage.goto(privateLink)
  await clickWhenAdmitted(approverPage, approverPage.getByRole('button', { name: 'Request membership review', exact: true }),
    approverPage.getByRole('heading', { name: 'Awaiting administrator review' }))
  await ownerPage.reload()
  await ownerPage.getByRole('button', { name: `Manage access for ${approver.email}`, exact: true }).click()
  await ownerPage.getByLabel('Access operation').selectOption('APPROVE')
  await ownerPage.getByLabel('Verified account reference', { exact: true }).fill(approver.id)
  await ownerPage.getByRole('checkbox', { name: 'I independently verified' }).check()
  await ownerPage.getByLabel('Reason for access change').fill('Verified the signed-in approver identity independently')
  await clickWhenAdmitted(ownerPage, ownerPage.getByRole('button', { name: 'Apply access change', exact: true }),
    ownerPage.getByText(`Membership approved for ${approver.email}. Current store access is shown in the refreshed table.`, { exact: true }))
  await expect.poll(async () => (await approver.context.request.get(`/api/v1/organizations/${organizationId}`)).status()).toBe(200)
  await approverPage.goto('/account')
  await approverPage.getByLabel('Organization', { exact: true }).selectOption(organizationId)
  await expect.poll(async () => {
    const active = await approver.context.request.get('/api/v1/auth/active-organization')
    return active.status() === 200 && (await active.json() as { id: string }).id === organizationId
  }, { timeout: 15000 }).toBe(true)
  await approverPage.goto(`/organizations/${organizationId}/stores`)
  const base = `/api/v1/organizations/${organizationId}`
  const response = await admitted(() => owner.context.request.get(`${base}/members`), 200)
  const members = await response.json() as { items: { id: string, userId: string, version: number, grants: { storeId: string, role: string, version: number }[] }[] }
  const membership = members.items.find(member => member.userId === approver.id)!
  return { membershipId: membership.id, membership }
}

async function grantStoreRole(request: APIRequestContext, organizationId: string, member: { id: string, version: number,
  grants: { storeId: string, role: string, version: number }[] }, storeId: string) {
  const result = await write<{ grants: { storeId: string, role: string }[] }>(request,
    `/api/v1/organizations/${organizationId}/members/${member.id}/store-grants/${storeId}`,
    { memberVersion: member.version, role: 'STORE_MANAGER', reason: 'Assign independent opening-count reviewer access' }, 200, 'PUT')
  return result
}

async function changeStoreRole(request: APIRequestContext, organizationId: string, membershipId: string,
  storeId: string, role: 'STORE_MANAGER' | 'INVENTORY_OPERATOR') {
  const base = `/api/v1/organizations/${organizationId}`
  const response = await admitted(() => request.get(`${base}/members`), 200)
  const members = await response.json() as { items: { id: string, version: number,
    grants: { storeId: string, role: string, version: number }[] }[] }
  const member = members.items.find(item => item.id === membershipId)!
  const grant = member.grants.find(item => item.storeId === storeId)!
  await write(request, `${base}/members/${membershipId}/store-grants/${storeId}`, {
    memberVersion: member.version, grantVersion: grant.version, role,
    reason: 'Revalidate the current opening activation permission',
  }, 200, 'PUT')
}

async function approveOpening(page: Page, organizationId: string, runId: string) {
  await page.goto(`/organizations/${organizationId}/data-imports/runs/${runId}`)
  await expect(page.getByText('PREVIEWED', { exact: true })).toBeVisible()
  const beforeApproval = await admitted(() => page.request.get(`/api/v1/organizations/${organizationId}/data-imports/runs/${runId}`), 200)
  const beforeActions = (await beforeApproval.json() as { allowedActions: string[] }).allowedActions
  expect(beforeActions).toContain('APPROVE_CUTOVER')
  expect(beforeActions).not.toContain('ACTIVATE')
  const acknowledgement = page.getByRole('checkbox', { name: 'I reviewed the complete count and approve the exact saved preview digest.' })
  await expect(acknowledgement).toBeVisible({ timeout: 10000 })
  await acknowledgement.check({ timeout: 10000 })
  await expect(acknowledgement).toBeChecked({ timeout: 5000 })
  const approveButton = page.getByRole('button', { name: 'Approve opening cutover', exact: true })
  await expect(approveButton).toBeEnabled({ timeout: 5000 })
  await approveButton.click({ timeout: 10000 })
  await expect(page.getByText('READY_TO_COMMIT', { exact: true })).toBeVisible()
  const readyForActivation = await admitted(() => page.request.get(`/api/v1/organizations/${organizationId}/data-imports/runs/${runId}`), 200)
  expect((await readyForActivation.json() as { allowedActions: string[] }).allowedActions).toContain('ACTIVATE')
}

function openingRows(store: string, sku: string, lot: string, firstLocation: string, secondLocation: string,
  date: string, reference: string, quantity: number) {
  return [
    'store,sku,lot,storage_location,quantity,as_of_date,source_reference',
    `${store},${sku},${lot},${firstLocation},${quantity},${date},count-${reference}-positive`,
    `${store},${sku},${lot},${secondLocation},0,${date},count-${reference}-zero`,
  ].join('\r\n')
}

function cutoverDates() {
  const instant = new Date(Date.now() - 120000)
  const parts = new Intl.DateTimeFormat('en-GB', { timeZone: 'Europe/Warsaw', year: 'numeric', month: '2-digit',
    day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZoneName: 'longOffset' }).formatToParts(instant)
  const value = (type: Intl.DateTimeFormatPartTypes) => parts.find(part => part.type === type)!.value
  const date = `${value('year')}-${value('month')}-${value('day')}`
  const offset = value('timeZoneName') === 'GMT' ? '+00:00' : value('timeZoneName').replace('GMT', '')
  const historyDate = localDateAt(new Date(instant.getTime() - 3 * 86400000))
  return { localDate: date, historyDate, cutoverAt: `${date}T${value('hour')}:${value('minute')}:${value('second')}${offset}` }
}

function localDateAt(instant: Date) {
  const parts = new Intl.DateTimeFormat('en-GB', { timeZone: 'Europe/Warsaw', year: 'numeric', month: '2-digit', day: '2-digit' }).formatToParts(instant)
  const value = (type: Intl.DateTimeFormatPartTypes) => parts.find(part => part.type === type)!.value
  return `${value('year')}-${value('month')}-${value('day')}`
}

async function admitted(operation: () => Promise<APIResponse>, expected: number) {
  let response: APIResponse | undefined
  await expect.poll(async () => {
    response = await operation()
    if (response.status() === 429) return false
    expect(response.status()).toBe(expected)
    return true
  }, { timeout: 20000, intervals: [600, 1100, 2100, 4100] }).toBe(true)
  return response!
}

async function postWithCsrf(request: APIRequestContext, path: string, body: unknown, expected: number) {
  const csrf = await admitted(() => request.get('/api/v1/auth/csrf'), 200)
  const { token } = await csrf.json() as { token: string }
  return admitted(() => request.post(path, { headers: { 'X-CSRF-TOKEN': token }, data: body }), expected)
}

async function write<T>(request: APIRequestContext, path: string, body: unknown, expected: number, method = 'POST'): Promise<T> {
  const csrf = await admitted(() => request.get('/api/v1/auth/csrf'), 200)
  const { token } = await csrf.json() as { token: string }
  const response = await admitted(() => request.fetch(path, { method, headers: { 'X-CSRF-TOKEN': token }, data: body }), expected)
  return await response.json() as T
}
