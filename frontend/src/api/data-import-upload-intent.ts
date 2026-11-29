import type { ImportDataset } from './data-imports'

export const IMPORT_UPLOAD_CONTRACT = 'data-import-upload-v1'
const INTENT_PREFIX = 'stockrescue.data-import-upload.v1.'
const INTENT_TTL_MS = 24 * 60 * 60 * 1000

export type UploadDelimiter = 'COMMA' | 'SEMICOLON'

export interface ImportUploadScope {
  actorId: string
  organizationId: string
  sourceId: string
  dataset: ImportDataset
  storeId: string | null
  delimiter: UploadDelimiter
  filename: string
}

export interface PreparedImportUpload extends ImportUploadScope {
  content: string
  byteLength: number
  fileSha256: string
  requestDigest: string
}

export interface ImportUploadIntent {
  version: 1
  contractVersion: typeof IMPORT_UPLOAD_CONTRACT
  requestId: string
  actorId: string
  organizationId: string
  sourceId: string
  dataset: ImportDataset
  storeId: string | null
  delimiter: UploadDelimiter
  byteLength: number
  fileSha256: string
  requestDigest: string
  createdAt: number
  expiresAt: number
}

export class UploadIntentMismatchError extends Error {
  constructor() {
    super('The selected file or import settings do not match the saved upload. Resume it with the original file and settings, or explicitly start a new upload.')
    this.name = 'UploadIntentMismatchError'
  }
}

export class UploadFileEncodingError extends Error {
  constructor() {
    super('The file is not valid UTF-8. Save a UTF-8 CSV and select it again.')
    this.name = 'UploadFileEncodingError'
  }
}

export class UploadOutcomeUnknownError extends Error {
  constructor() {
    super('The server response did not include the saved import run. Check or resume the original upload.')
    this.name = 'UploadOutcomeUnknownError'
  }
}

export async function prepareImportUpload(file: File, scope: ImportUploadScope): Promise<PreparedImportUpload> {
  const bytes = new Uint8Array(await file.arrayBuffer())
  const fileSha256 = hex(await crypto.subtle.digest('SHA-256', bytes))
  const semanticRequest = new TextEncoder().encode([
    IMPORT_UPLOAD_CONTRACT,
    scope.sourceId,
    scope.dataset,
    scope.storeId ?? 'organization',
    scope.filename,
    scope.delimiter === 'COMMA' ? ',' : ';',
  ].join('\0'))
  const request = new Uint8Array(semanticRequest.length + 32)
  request.set(semanticRequest)
  request.set(fromHex(fileSha256), semanticRequest.length)
  const requestDigest = hex(await crypto.subtle.digest('SHA-256', request))
  let content: string
  try {
    content = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes)
  } catch {
    throw new UploadFileEncodingError()
  }
  return { ...scope, content, byteLength: bytes.byteLength, fileSha256, requestDigest }
}

export function newImportUploadIntent(upload: PreparedImportUpload, requestId: string = crypto.randomUUID()): ImportUploadIntent {
  const createdAt = Date.now()
  return {
    version: 1,
    contractVersion: IMPORT_UPLOAD_CONTRACT,
    requestId,
    actorId: upload.actorId,
    organizationId: upload.organizationId,
    sourceId: upload.sourceId,
    dataset: upload.dataset,
    storeId: upload.storeId,
    delimiter: upload.delimiter,
    byteLength: upload.byteLength,
    fileSha256: upload.fileSha256,
    requestDigest: upload.requestDigest,
    createdAt,
    expiresAt: createdAt + INTENT_TTL_MS,
  }
}

export function matchesImportUploadIntent(intent: ImportUploadIntent, upload: PreparedImportUpload): boolean {
  return intent.actorId === upload.actorId
    && intent.organizationId === upload.organizationId
    && intent.contractVersion === IMPORT_UPLOAD_CONTRACT
    && intent.sourceId === upload.sourceId
    && intent.dataset === upload.dataset
    && intent.storeId === upload.storeId
    && intent.delimiter === upload.delimiter
    && intent.byteLength === upload.byteLength
    && intent.fileSha256 === upload.fileSha256
    && intent.requestDigest === upload.requestDigest
}

export function importUploadIntentKey(actorId: string, organizationId: string) {
  return `${INTENT_PREFIX}${actorId}.${organizationId}`
}

export function readImportUploadIntent(actorId: string, organizationId: string, now = Date.now()): ImportUploadIntent | null {
  const key = importUploadIntentKey(actorId, organizationId)
  pruneImportUploadIntents(now)
  let raw: string | null
  try {
    raw = window.sessionStorage.getItem(key)
  } catch { return null }
  if (!raw) return null
  let parsed: unknown
  try { parsed = JSON.parse(raw) }
  catch {
    try { window.sessionStorage.removeItem(key) } catch { /* Ignore disabled storage. */ }
    return null
  }
  if (!isIntent(parsed, now) || parsed.actorId !== actorId || parsed.organizationId !== organizationId) {
    try { window.sessionStorage.removeItem(key) } catch { /* Ignore disabled storage. */ }
    return null
  }
  return parsed
}

export function saveImportUploadIntent(intent: ImportUploadIntent) {
  try {
    window.sessionStorage.setItem(importUploadIntentKey(intent.actorId, intent.organizationId), JSON.stringify(intent))
  } catch {
    throw new Error('The browser could not save upload recovery metadata in this tab. No upload was sent; enable session storage and try again.')
  }
}

export function clearImportUploadIntent(actorId: string, organizationId: string, requestId?: string) {
  const key = importUploadIntentKey(actorId, organizationId)
  try {
    if (requestId) {
      const current = readImportUploadIntent(actorId, organizationId)
      if (current && current.requestId !== requestId) return
    }
    window.sessionStorage.removeItem(key)
  } catch { /* Storage cleanup is best effort; the intent is scoped and expires. */ }
}

export function clearDataImportUploadIntents() {
  try {
    for (let index = window.sessionStorage.length - 1; index >= 0; index--) {
      const key = window.sessionStorage.key(index)
      if (key?.startsWith(INTENT_PREFIX)) window.sessionStorage.removeItem(key)
    }
  } catch { /* Session storage is tab scoped and contains no file contents. */ }
}

function isIntent(value: unknown, now: number): value is ImportUploadIntent {
  if (!value || typeof value !== 'object') return false
  const intent = value as Partial<ImportUploadIntent>
  return intent.version === 1
    && intent.contractVersion === IMPORT_UPLOAD_CONTRACT
    && typeof intent.requestId === 'string'
    && typeof intent.actorId === 'string'
    && typeof intent.organizationId === 'string'
    && typeof intent.sourceId === 'string'
    && ['PRODUCTS', 'STORES', 'LOTS', 'DAILY_SALES', 'AVAILABILITY', 'OPENING_STOCK'].includes(String(intent.dataset))
    && (intent.storeId === null || typeof intent.storeId === 'string')
    && (intent.delimiter === 'COMMA' || intent.delimiter === 'SEMICOLON')
    && Number.isSafeInteger(intent.byteLength) && Number(intent.byteLength) > 0
    && isSha256(intent.fileSha256) && isSha256(intent.requestDigest)
    && Number.isSafeInteger(intent.createdAt) && Number.isSafeInteger(intent.expiresAt)
    && Number(intent.expiresAt) - Number(intent.createdAt) === INTENT_TTL_MS
    && Number(intent.createdAt) <= now
    && Number(intent.expiresAt) > now
    && Object.keys(value).every(key => [
      'version', 'contractVersion', 'requestId', 'actorId', 'organizationId', 'sourceId', 'dataset', 'storeId',
      'delimiter', 'byteLength', 'fileSha256', 'requestDigest', 'createdAt', 'expiresAt',
    ].includes(key))
}

function pruneImportUploadIntents(now: number) {
  try {
    for (let index = window.sessionStorage.length - 1; index >= 0; index--) {
      const key = window.sessionStorage.key(index)
      if (!key?.startsWith(INTENT_PREFIX)) continue
      const raw = window.sessionStorage.getItem(key)
      if (!raw) continue
      try {
        const parsed: unknown = JSON.parse(raw)
        if (!isIntent(parsed, now)
          || key !== importUploadIntentKey(parsed.actorId, parsed.organizationId)) window.sessionStorage.removeItem(key)
      } catch { window.sessionStorage.removeItem(key) }
    }
  } catch { /* Expired intent cleanup is best effort; each record remains tenant scoped. */ }
}

function isSha256(value: unknown): value is string {
  return typeof value === 'string' && /^[0-9a-f]{64}$/.test(value)
}

function fromHex(value: string) {
  return new Uint8Array(value.match(/.{2}/g)!.map(byte => Number.parseInt(byte, 16)))
}

function hex(bytes: ArrayBuffer) {
  return Array.from(new Uint8Array(bytes), byte => byte.toString(16).padStart(2, '0')).join('')
}
