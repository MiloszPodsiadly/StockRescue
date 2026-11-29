import type { DataImportPreviewPage, DataImportRunView } from '@/api/data-imports'

export type ImportReviewAction = NonNullable<DataImportRunView['allowedActions']>[number]
export type ImportReviewConfirmation = 'warningAcknowledged' | 'previewConfirmed' | 'cutoverApproved' | 'activationConfirmed' | 'abortConfirmed'

export type ImportReviewContext = {
  actorId: string
  organizationId: string
  runId: string
  dataset: DataImportRunView['dataset'] | null
  storeId: string | null
  status: DataImportRunView['status'] | null
  runVersion: number | null
  mappingRevision: number
  validationRevision: number
  previewDigest: string | null
  previewManifestId: string | null
  countManifestId: string | null
  approvalId: string | null
  warningCount: number | null
  warningSetDigest: string | null
  cacheRevision: number
  allowedActions: ImportReviewAction[]
}

export type ImportReviewConsent = {
  contextKey: string
  confirmations: Partial<Record<ImportReviewConfirmation, boolean>>
}

export function captureImportReviewContext(input: {
  actorId: string
  organizationId: string
  runId: string
  run: DataImportRunView
  preview?: DataImportPreviewPage
  cacheRevision?: number
}): ImportReviewContext {
  const { actorId, organizationId, runId, run, preview } = input
  const exactPreview = Boolean(preview && preview.runId === runId && preview.previewId === run.previewManifestId
    && preview.previewSha256 === run.previewSha256 && preview.mappingRevision === run.mappingRevision
    && preview.validationRevision === run.validationRevision)
  const warningCount = exactPreview ? preview?.warningCount ?? 0 : null
  const previewDigest = exactPreview ? run.previewSha256 ?? null : null
  return {
    actorId,
    organizationId,
    runId,
    dataset: run.dataset ?? null,
    storeId: run.storeId ?? null,
    status: run.status ?? null,
    runVersion: typeof run.version === 'number' ? run.version : null,
    mappingRevision: run.mappingRevision ?? 0,
    validationRevision: run.validationRevision ?? 0,
    previewDigest,
    previewManifestId: exactPreview ? run.previewManifestId ?? null : null,
    countManifestId: exactPreview ? run.countManifestId ?? null : null,
    approvalId: exactPreview ? run.approvalId ?? null : null,
    warningCount,
    warningSetDigest: exactPreview && previewDigest
      ? `${previewDigest}:${run.validationRevision ?? 0}:${warningCount}` : null,
    cacheRevision: input.cacheRevision ?? 0,
    allowedActions: [...(run.allowedActions ?? [])].sort(),
  }
}

export function importReviewContextKey(context: ImportReviewContext): string {
  return JSON.stringify(context)
}

export function hasImportReviewConsent(consent: ImportReviewConsent, key: string,
  confirmation: ImportReviewConfirmation): boolean {
  return consent.contextKey === key && consent.confirmations[confirmation] === true
}

export function updateImportReviewConsent(current: ImportReviewConsent, key: string,
  confirmation: ImportReviewConfirmation, checked: boolean): ImportReviewConsent {
  const confirmations = current.contextKey === key ? current.confirmations : {}
  return { contextKey: key, confirmations: { ...confirmations, [confirmation]: checked } }
}

