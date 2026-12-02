import type { components, operations } from './schema'
import { api, ApiError, csrf, requestSignal } from './client'

export type ImportDataset = NonNullable<components['schemas']['RunSummary']['dataset']>
export type ImportRunStatus = NonNullable<components['schemas']['RunSummary']['status']>
export type DataImportRunSummary = components['schemas']['RunSummary']
export type DataImportRunView = components['schemas']['RunView']
export type DataImportSource = components['schemas']['DataImportSource']
export type DataImportTemplate = components['schemas']['TemplateView']
export type DataImportMapping = components['schemas']['MappingView']
export type DataImportValidation = components['schemas']['ValidationResult']
export type DataImportIssue = components['schemas']['IssueView']
export type DataImportPreview = components['schemas']['PreviewView']
export type DataImportPreviewPage = components['schemas']['PreviewPage']
export type DataImportActivation = components['schemas']['ActivationResult']
export type DataImportDelivery = components['schemas']['DataImportEventDelivery']
export type ImportRunQuery = NonNullable<operations['listDataImportRuns']['parameters']['query']>
export type DataImportIssueQuery = NonNullable<operations['listDataImportIssues']['parameters']['query']>
export type DataImportColumn = components['schemas']['ColumnMapping']

const base = '/api/v1/organizations/{organizationId}/data-imports'

export async function listImportRuns(organizationId: string, query: ImportRunQuery, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs`, {
    params: { path: { organizationId }, query }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function listImportSources(organizationId: string, offset: number, signal: AbortSignal, limit = 25) {
  const { data, error, response } = await api.GET(`${base}/sources`, {
    params: { path: { organizationId }, query: { offset, limit } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function registerImportSource(organizationId: string, body: components['schemas']['RegisterSourceRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/sources`, {
    params: { path: { organizationId }, ...await csrf(signal) }, body, signal: requestSignal(signal),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportTemplate(organizationId: string, dataset: ImportDataset, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/templates/{dataset}`, {
    params: { path: { organizationId, dataset } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function uploadImportCsv(organizationId: string, input: {
  requestId: string, sourceId: string, dataset: ImportDataset, storeId?: string,
  filename: string, delimiter: 'COMMA' | 'SEMICOLON', content: string,
}, signal: AbortSignal) {
  const security = await csrf(signal)
  const { data, error, response } = await api.POST(`${base}/uploads`, {
    params: {
      path: { organizationId },
      query: { sourceId: input.sourceId, dataset: input.dataset, ...(input.storeId ? { storeId: input.storeId } : {}), filename: input.filename, delimiter: input.delimiter },
      header: { ...security.header, 'Idempotency-Key': input.requestId },
    },
    body: input.content,
    bodySerializer: body => body as string,
    headers: { 'Content-Type': 'text/csv; charset=UTF-8' },
    signal: requestSignal(signal, 120_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportRun(organizationId: string, runId: string, signal: AbortSignal, afterRecordNumber = 0) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}`, {
    params: { path: { organizationId, runId }, query: { afterRecordNumber, limit: 25 } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportMapping(organizationId: string, runId: string, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}/mapping`, {
    params: { path: { organizationId, runId } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function saveImportMapping(organizationId: string, runId: string, body: components['schemas']['MappingRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/mapping`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, body, signal: requestSignal(signal),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function validateImportRun(organizationId: string, runId: string, signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/validation`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, signal: requestSignal(signal, 95_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function listImportIssues(organizationId: string, runId: string, query: DataImportIssueQuery, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}/issues`, {
    params: { path: { organizationId, runId }, query }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function downloadImportIssueReport(organizationId: string, runId: string,
  query: DataImportIssueQuery & { limit?: number }, signal: AbortSignal) {
  const { data, response } = await api.GET(`${base}/runs/{runId}/issues.csv`, {
    params: { path: { organizationId, runId }, query }, parseAs: 'blob', signal: requestSignal(signal),
  })
  if (!response.ok || !data) throw new ApiError(response)
  return { blob: data, hasMore: response.headers.get('X-Has-More') === 'true',
    nextAfterIssueId: response.headers.get('X-Next-Issue-Id') }
}

export async function createImportPreview(organizationId: string, runId: string, body: components['schemas']['PreviewRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/preview`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, body, signal: requestSignal(signal, 95_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportPreview(organizationId: string, runId: string, mappingRevision: number,
  validationRevision: number, afterRecordNumber: number, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}/preview`, {
    params: { path: { organizationId, runId }, query: { mappingRevision, validationRevision, afterRecordNumber, limit: 25 } },
    signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function confirmImportPreview(organizationId: string, runId: string,
  body: components['schemas']['ConfirmationRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/preview/confirm`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, body, signal: requestSignal(signal, 95_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function approveImportCutover(organizationId: string, runId: string,
  body: components['schemas']['CutoverApprovalRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/cutover-approval`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, body, signal: requestSignal(signal, 95_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function activateImportRun(organizationId: string, runId: string,
  body: components['schemas']['ActivateImportRequest'], signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/activate`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, body, signal: requestSignal(signal, 95_000),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportActivationOutcome(organizationId: string, runId: string, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}/activation-outcome`, {
    params: { path: { organizationId, runId } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function getImportEventDelivery(organizationId: string, runId: string, signal: AbortSignal) {
  const { data, error, response } = await api.GET(`${base}/runs/{runId}/event-delivery`, {
    params: { path: { organizationId, runId } }, signal: requestSignal(signal),
  })
  if (!data) throw new ApiError(response, error)
  return data
}

export async function abortImportRun(organizationId: string, runId: string, signal: AbortSignal) {
  const { data, error, response } = await api.POST(`${base}/runs/{runId}/abort`, {
    params: { path: { organizationId, runId }, ...await csrf(signal) }, signal: requestSignal(signal),
  })
  signal.throwIfAborted()
  if (!data) throw new ApiError(response, error)
  return data
}
