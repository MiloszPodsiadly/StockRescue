import { describe, expect, it } from 'vitest'
import type { DataImportPreviewPage, DataImportRunView } from '@/api/data-imports'
import {
  captureImportReviewContext, hasImportReviewConsent, importReviewContextKey, updateImportReviewConsent,
} from './import-review-context'

const run: DataImportRunView = {
  runId: 'run-1', dataset: 'PRODUCTS', status: 'PREVIEWED', version: 8,
  mappingRevision: 3, validationRevision: 4, previewSha256: 'digest-x', previewManifestId: 'manifest-x',
  warningCount: 2, allowedActions: ['READ_RUN', 'CONFIRM_PREVIEW'],
}
const preview: DataImportPreviewPage = {
  runId: 'run-1', previewId: 'manifest-x', previewSha256: 'digest-x', mappingRevision: 3,
  validationRevision: 4, warningCount: 2, normalizedSha256: 'normalized-x',
}

describe('import review context', () => {
  it('invalidates consent when a refreshed preview changes and does not transfer the checkbox', () => {
    const x = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1', run, preview, cacheRevision: 10 })
    const xKey = importReviewContextKey(x)
    let consent = updateImportReviewConsent({ contextKey: '', confirmations: {} }, xKey, 'previewConfirmed', true)
    expect(hasImportReviewConsent(consent, xKey, 'previewConfirmed')).toBe(true)

    const changedRun = { ...run, version: 9, previewSha256: 'digest-y', previewManifestId: 'manifest-y' }
    const changedPreview = { ...preview, previewSha256: 'digest-y', previewId: 'manifest-y' }
    const y = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1', run: changedRun,
      preview: changedPreview, cacheRevision: 11 })
    const yKey = importReviewContextKey(y)
    expect(hasImportReviewConsent(consent, yKey, 'previewConfirmed')).toBe(false)
    consent = updateImportReviewConsent(consent, yKey, 'warningAcknowledged', true)
    expect(consent.confirmations).toEqual({ warningAcknowledged: true })
    expect(hasImportReviewConsent(consent, yKey, 'previewConfirmed')).toBe(false)
    const restoredPermissionContext = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1',
      run, preview, cacheRevision: 12 })
    expect(importReviewContextKey(restoredPermissionContext)).not.toBe(xKey)
    expect(hasImportReviewConsent(consent, importReviewContextKey(restoredPermissionContext), 'previewConfirmed')).toBe(false)
  })

  it('invalidates warning review when warnings or permissions change', () => {
    const x = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1', run, preview })
    const xKey = importReviewContextKey(x)
    const consent = updateImportReviewConsent({ contextKey: '', confirmations: {} }, xKey, 'warningAcknowledged', true)
    const changedWarning = { ...preview, warningCount: 1 }
    const warningContext = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1', run, preview: changedWarning })
    const permissionContext = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1',
      run: { ...run, allowedActions: ['READ_RUN'] }, preview })
    expect(hasImportReviewConsent(consent, importReviewContextKey(warningContext), 'warningAcknowledged')).toBe(false)
    expect(hasImportReviewConsent(consent, importReviewContextKey(permissionContext), 'warningAcknowledged')).toBe(false)
  })

  it('does not capture an out-of-date preview page as current review evidence', () => {
    const context = captureImportReviewContext({ actorId: 'actor', organizationId: 'org', runId: 'run-1',
      run, preview: { ...preview, validationRevision: 2 } })
    expect(context.previewDigest).toBeNull()
    expect(context.warningSetDigest).toBeNull()
  })
})
