import { createHash, webcrypto } from 'node:crypto'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { announceSessionChange } from './session-events'
import {
  clearDataImportUploadIntents, importUploadIntentKey, matchesImportUploadIntent, newImportUploadIntent,
  prepareImportUpload, readImportUploadIntent, saveImportUploadIntent,
} from './data-import-upload-intent'

const csv = 'sku,name\nBREAD-1,Wholegrain bread\n'
const scope = {
  actorId: 'actor-1', organizationId: 'organization-1', sourceId: 'source-1', dataset: 'PRODUCTS' as const,
  storeId: null, delimiter: 'COMMA' as const, filename: 'catalog.csv',
}

beforeEach(() => { vi.stubGlobal('crypto', webcrypto); clearDataImportUploadIntents() })
afterEach(() => { clearDataImportUploadIntents(); vi.unstubAllGlobals() })

it('matches the server upload digest contract and persists only expiring tenant-scoped intent metadata', async () => {
  const file = new File([csv], scope.filename, { type: 'text/csv' })
  const prepared = await prepareImportUpload(file, scope)
  const fileHash = createHash('sha256').update(Buffer.from(csv, 'utf8')).digest()
  const requestBytes = Buffer.from([
    'data-import-upload-v1', scope.sourceId, scope.dataset, 'organization', scope.filename, ',',
  ].join('\0'), 'utf8')
  const requestDigest = createHash('sha256').update(Buffer.concat([requestBytes, fileHash])).digest('hex')
  expect(prepared.fileSha256).toBe(fileHash.toString('hex'))
  expect(prepared.requestDigest).toBe(requestDigest)
  expect(prepared.byteLength).toBe(Buffer.byteLength(csv, 'utf8'))

  const intent = newImportUploadIntent(prepared, 'stable-request-id')
  saveImportUploadIntent(intent)
  const saved = window.sessionStorage.getItem(importUploadIntentKey(scope.actorId, scope.organizationId))!
  expect(JSON.parse(saved)).toEqual(intent)
  expect(saved).not.toContain(csv)
  expect(saved).not.toContain(scope.filename)
  expect(readImportUploadIntent(scope.actorId, scope.organizationId)).toEqual(intent)
  expect(readImportUploadIntent('another-actor', scope.organizationId)).toBeNull()
  expect(window.sessionStorage.getItem(importUploadIntentKey(scope.actorId, scope.organizationId))).toBe(saved)
  expect(readImportUploadIntent(scope.actorId, 'another-organization')).toBeNull()
  expect(readImportUploadIntent(scope.actorId, scope.organizationId)).toEqual(intent)
})

it('reuses only an exact file and upload scope, and removes expired recovery metadata', async () => {
  const prepared = await prepareImportUpload(new File([csv], scope.filename), scope)
  const intent = newImportUploadIntent(prepared, 'stable-request-id')
  expect(matchesImportUploadIntent(intent, prepared)).toBe(true)

  const changedBytes = await prepareImportUpload(new File([csv.replace('BREAD-1', 'BREAD-2')], scope.filename), scope)
  const changedSource = await prepareImportUpload(new File([csv], scope.filename), { ...scope, sourceId: 'source-2' })
  const changedDelimiter = await prepareImportUpload(new File([csv], scope.filename), { ...scope, delimiter: 'SEMICOLON' })
  expect(matchesImportUploadIntent(intent, changedBytes)).toBe(false)
  expect(matchesImportUploadIntent(intent, changedSource)).toBe(false)
  expect(matchesImportUploadIntent(intent, changedDelimiter)).toBe(false)

  saveImportUploadIntent(intent)
  expect(readImportUploadIntent(scope.actorId, scope.organizationId, intent.expiresAt)).toBeNull()
  expect(window.sessionStorage.getItem(importUploadIntentKey(scope.actorId, scope.organizationId))).toBeNull()
})

it('keeps invalid UTF-8 out of any upload intent', async () => {
  await expect(prepareImportUpload(new File([new Uint8Array([0xc3, 0x28])], scope.filename), scope))
    .rejects.toThrow('not valid UTF-8')
  expect(window.sessionStorage.length).toBe(0)
})

it('preserves a UTF-8 byte order mark so the transmitted body matches the hashed file bytes', async () => {
  const bytes = new Uint8Array([0xef, 0xbb, 0xbf, ...Buffer.from(csv, 'utf8')])
  const prepared = await prepareImportUpload(new File([bytes], scope.filename), scope)
  const transmittedBytes = new TextEncoder().encode(prepared.content)
  expect(prepared.content.charCodeAt(0)).toBe(0xfeff)
  expect(Array.from(transmittedBytes)).toEqual(Array.from(bytes))
})

it('clears pending upload recovery metadata when the authenticated session changes', async () => {
  const prepared = await prepareImportUpload(new File([csv], scope.filename), scope)
  saveImportUploadIntent(newImportUploadIntent(prepared))
  expect(window.sessionStorage.length).toBe(1)
  announceSessionChange()
  expect(window.sessionStorage.length).toBe(0)
})
