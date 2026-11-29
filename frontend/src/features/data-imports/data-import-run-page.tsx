import { useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import type { components } from '@/api/schema'
import { errorMessage } from '@/api/client'
import { getStore } from '@/api/stores'
import { AppLink } from '@/components/app-link'
import { StateMessage } from '@/components/state-message'
import { Button } from '@/components/ui/button'
import {
  type DataImportIssueQuery, type ImportDataset,
  abortImportRun, activateImportRun, approveImportCutover, confirmImportPreview,
  createImportPreview, downloadImportIssueReport, getImportEventDelivery, getImportMapping,
  getImportActivationOutcome, getImportPreview, getImportRun, getImportTemplate, listImportIssues, saveImportMapping,
  validateImportRun,
} from '@/api/data-imports'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantKey, useTenantRequests } from '../organizations/tenant-requests'
import {
  canEditImportMapping, formatImportKind, importDatasets, initialColumnTargets,
  isImportProcessing, isTerminalImportStatus, readManifestFacts, statusDescription,
} from './data-import-utils'
import {
  captureImportReviewContext, hasImportReviewConsent, importReviewContextKey, updateImportReviewConsent,
  type ImportReviewAction, type ImportReviewConfirmation, type ImportReviewContext,
} from './import-review-context'

type ColumnDraft = { sourceColumn: string, targetField: string, ignored: boolean }
type MappingDraft = {
  key: string,
  columns: ColumnDraft[],
  dateFormat: '' | 'NONE' | 'ISO_8601',
  quantityFormat: '' | 'NONE' | 'INTEGER_EA',
}
type IssueFilters = { code?: string, severity?: 'WARNING' | 'ERROR', recordNumber?: number, fieldKey?: string }

export function DataImportRunPage() {
  const { organizationId, runId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && runId && <DataImportRunWorkspace organizationId={organizationId} runId={runId} />}</OrganizationPage>
}

function DataImportRunWorkspace({ organizationId, runId }: { organizationId: string, runId: string }) {
  const tenantKey = useTenantKey()
  const tenantRequest = useTenantRequests()
  const client = useQueryClient()
  const [mappingDraft, setMappingDraft] = useState<MappingDraft | null>(null)
  const [reviewConsent, setReviewConsent] = useState({ contextKey: '', confirmations: {} as Partial<Record<ImportReviewConfirmation, boolean>> })
  const [issueCodeDraft, setIssueCodeDraft] = useState('')
  const [issueSeverityDraft, setIssueSeverityDraft] = useState<'' | 'WARNING' | 'ERROR'>('')
  const [issueRowDraft, setIssueRowDraft] = useState('')
  const [issueColumnDraft, setIssueColumnDraft] = useState('')
  const [issueFilterError, setIssueFilterError] = useState('')
  const [issueFilters, setIssueFilters] = useState<IssueFilters>({})
  const [issueAfter, setIssueAfter] = useState<string | undefined>()
  const [issueHistory, setIssueHistory] = useState<(string | undefined)[]>([])
  const [previewAfter, setPreviewAfter] = useState(0)
  const [previewHistory, setPreviewHistory] = useState<number[]>([])
  const [sourceDocumentType, setSourceDocumentType] = useState('PHYSICAL_COUNT')
  const [sourceDocumentReference, setSourceDocumentReference] = useState('')
  const [cutoverAt, setCutoverAt] = useState('')
  const [recoveryNotice, setRecoveryNotice] = useState(false)

  const run = useQuery({
    queryKey: [...tenantKey, 'data-import-run', runId],
    queryFn: ({ signal }) => getImportRun(organizationId, runId, signal),
    refetchOnWindowFocus: true,
    refetchInterval: query => isImportProcessing(query.state.data?.status) ? 2500 : false,
  })
  const dataset = run.data?.dataset as ImportDataset | undefined
  const status = run.data?.status
  const allows = (action: ImportReviewAction) => run.data?.allowedActions?.includes(action) ?? false
  const mappingRevision = run.data?.mappingRevision ?? 0
  const validationRevision = run.data?.validationRevision ?? 0
  const template = useQuery({
    queryKey: [...tenantKey, 'data-import-template', dataset],
    queryFn: ({ signal }) => getImportTemplate(organizationId, dataset!, signal),
    enabled: Boolean(dataset),
  })
  const mapping = useQuery({
    queryKey: [...tenantKey, 'data-import-mapping', runId, mappingRevision],
    queryFn: ({ signal }) => getImportMapping(organizationId, runId, signal),
    enabled: mappingRevision > 0 && allows('READ_MAPPING'),
  })
  const store = useQuery({
    queryKey: [...tenantKey, 'data-import-store', run.data?.storeId],
    queryFn: ({ signal }) => getStore(organizationId, run.data!.storeId!, signal),
    enabled: dataset === 'OPENING_STOCK' && Boolean(run.data?.storeId),
  })
  const mappingDraftKey = `${runId}:${mappingRevision}:${mapping.data?.mappingSha256 ?? (mappingRevision > 0 ? 'loading' : 'new')}:${template.data?.schemaVersion ?? 0}`
  const initialMappingDraft = (): MappingDraft => {
    const fields = template.data?.fields ?? []
    const saved = mapping.data?.mapping
    return {
      key: mappingDraftKey,
      columns: initialColumnTargets(run.data?.headers ?? [], saved, fields.map(field => field.key ?? '')),
      dateFormat: fields.some(field => field.kind === 'DATE') ? saved?.dateFormat ?? '' : 'NONE',
      quantityFormat: fields.some(field => field.kind === 'QUANTITY_EA') ? saved?.quantityFormat ?? '' : 'NONE',
    }
  }
  const currentMappingDraft = mappingDraft?.key === mappingDraftKey ? mappingDraft : initialMappingDraft()
  const columns = currentMappingDraft.columns
  const dateFormat = currentMappingDraft.dateFormat
  const quantityFormat = currentMappingDraft.quantityFormat
  function updateMappingDraft(update: Partial<Omit<MappingDraft, 'key'>>) {
    const base = mappingDraft?.key === mappingDraftKey ? mappingDraft : initialMappingDraft()
    setMappingDraft({ ...base, ...update, key: mappingDraftKey })
  }
  const validationIsCurrent = status === 'VALIDATED' || status === 'VALIDATED_WITH_WARNINGS'
    || status === 'PREVIEWED' || status === 'READY_TO_COMMIT'
    || status === 'COMMITTING' || status === 'COMMITTED' || status === 'RECONCILED' || status === 'DUPLICATE'
    || status === 'FAILED_TERMINAL' && Boolean(run.data?.previewSha256)
    || status === 'ABORTED' && Boolean(run.data?.previewSha256)
    || status === 'FAILED_RECOVERABLE' && ['VALIDATED', 'VALIDATED_WITH_WARNINGS', 'PREVIEWED', 'READY_TO_COMMIT'].includes(run.data?.retryStatus ?? '')
  const issueQuery: DataImportIssueQuery = {
    validationRevision, limit: 50,
    ...(issueAfter ? { afterIssueId: issueAfter } : {}),
    ...issueFilters,
  }
  const issues = useQuery({
    queryKey: [...tenantKey, 'data-import-issues', runId, issueQuery],
    queryFn: ({ signal }) => listImportIssues(organizationId, runId, issueQuery, signal),
    enabled: validationRevision > 0 && validationIsCurrent && allows('READ_ISSUES'),
  })
  const canReadPreview = (status === 'PREVIEWED' || status === 'READY_TO_COMMIT')
    && mappingRevision > 0 && validationRevision > 0 && allows('READ_PREVIEW')
  const preview = useQuery({
    queryKey: [...tenantKey, 'data-import-preview', runId, mappingRevision, validationRevision,
      run.data?.previewManifestId, run.data?.previewSha256, previewAfter],
    queryFn: ({ signal }) => getImportPreview(organizationId, runId, mappingRevision, validationRevision, previewAfter, signal),
    enabled: canReadPreview,
  })
  const reviewContext = run.data ? captureImportReviewContext({ actorId: tenantKey[1], organizationId, runId,
    run: run.data, preview: preview.data, cacheRevision: Math.max(run.dataUpdatedAt, preview.dataUpdatedAt) }) : null
  const reviewKey = reviewContext ? importReviewContextKey(reviewContext) : ''
  const hasConsent = (name: ImportReviewConfirmation) => Boolean(reviewKey
    && hasImportReviewConsent(reviewConsent, reviewKey, name))
  const updateConsent = (name: ImportReviewConfirmation, checked: boolean) => {
    if (reviewKey) setReviewConsent(current => updateImportReviewConsent(current, reviewKey, name, checked))
  }
  const reviewCurrent = Boolean(reviewContext?.previewDigest && reviewContext.previewManifestId
    && reviewContext.warningSetDigest && !run.isFetching && !preview.isFetching)
  const delivery = useQuery({
    queryKey: [...tenantKey, 'data-import-event-delivery', runId],
    queryFn: ({ signal }) => getImportEventDelivery(organizationId, runId, signal),
    enabled: (status === 'COMMITTED' || status === 'RECONCILED') && allows('READ_EVENT_DELIVERY'),
    refetchOnWindowFocus: true,
    refetchInterval: query => ['PENDING', 'RETRYING'].includes(query.state.data?.deliveryStatus ?? '') ? 10000 : false,
  })

  const saveMapping = useMutation({
    mutationFn: ({ context, body }: { context: ImportReviewContext, body: components['schemas']['MappingRequest'] }) =>
      saveImportMapping(context.organizationId, context.runId, body, tenantRequest()),
    onSuccess: async () => {
      setMappingDraft(null)
      setIssueFilters({})
      setIssueCodeDraft('')
      setIssueSeverityDraft('')
      setIssueRowDraft('')
      setIssueColumnDraft('')
      setIssueAfter(undefined)
      setIssueHistory([])
      setPreviewAfter(0)
      setPreviewHistory([])
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-mapping', runId] })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-issues', runId] })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-preview', runId] })
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const validate = useMutation({
    mutationFn: (context: ImportReviewContext) => validateImportRun(context.organizationId, context.runId, tenantRequest()),
    onSuccess: async result => {
      setIssueFilters({})
      setIssueCodeDraft('')
      setIssueSeverityDraft('')
      setIssueRowDraft('')
      setIssueColumnDraft('')
      setIssueAfter(undefined)
      setIssueHistory([])
      setPreviewAfter(0)
      setPreviewHistory([])
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-issues', runId] })
      return result
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const createPreview = useMutation({
    mutationFn: ({ context, body }: { context: ImportReviewContext, body: components['schemas']['PreviewRequest'] }) => {
      return createImportPreview(context.organizationId, context.runId, body, tenantRequest())
    },
    onSuccess: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const confirmPreview = useMutation({
    mutationFn: ({ context, acknowledgeWarnings }: { context: ImportReviewContext, acknowledgeWarnings: boolean }) => {
      if (!context.previewDigest) throw new Error('The reviewed preview is no longer current. Reload it before confirming.')
      return confirmImportPreview(context.organizationId, context.runId, {
        previewSha256: context.previewDigest,
        acknowledgeWarnings,
        ...(context.dataset === 'STORES' ? { storeCreationMode: 'IMPORT_ONBOARDING' as const } : {}),
      }, tenantRequest())
    },
    onSuccess: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const approveCutover = useMutation({
    mutationFn: (context: ImportReviewContext) => {
      if (!context.previewDigest) throw new Error('The reviewed physical count is no longer current. Reload it before approval.')
      return approveImportCutover(context.organizationId, context.runId, {
        confirmed: true, previewSha256: context.previewDigest,
      }, tenantRequest())
    },
    onSuccess: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const activate = useMutation({
    mutationFn: ({ context, intent }: { context: ImportReviewContext, intent: components['schemas']['ActivateImportRequest'] }) =>
      activateImportRun(context.organizationId, context.runId, intent, tenantRequest()),
    onSuccess: async (_result, { context }) => {
      setRecoveryNotice(false)
      setReviewConsent({ contextKey: '', confirmations: {} })
      const contextTenantKey = ['tenant', context.actorId, context.organizationId]
      await client.invalidateQueries({ queryKey: [...contextTenantKey, 'data-import-run', context.runId] })
      await client.invalidateQueries({ queryKey: [...contextTenantKey, 'data-import-event-delivery', context.runId] })
      await client.invalidateQueries({ queryKey: [...contextTenantKey, 'stores'] })
      if (context.storeId) {
        await client.invalidateQueries({ queryKey: [...contextTenantKey, 'inventory', context.storeId] })
        await client.invalidateQueries({ queryKey: [...contextTenantKey, 'store', context.storeId] })
      }
    },
    onError: async () => {
      setRecoveryNotice(true)
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const recoverOutcome = useMutation({
    mutationFn: (context: ImportReviewContext) => getImportActivationOutcome(context.organizationId, context.runId, tenantRequest()),
  })
  const abort = useMutation({
    mutationFn: (context: ImportReviewContext) => abortImportRun(context.organizationId, context.runId, tenantRequest()),
    onSuccess: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
    onError: async () => {
      setReviewConsent({ contextKey: '', confirmations: {} })
      await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-run', runId] })
    },
  })
  const report = useMutation({
    mutationFn: ({ context, query }: { context: ImportReviewContext, query: DataImportIssueQuery }) =>
      downloadImportIssueReport(context.organizationId, context.runId, { ...query, limit: 500 }, tenantRequest()),
    onSuccess: (result, { context }) => {
      downloadBlob(result.blob, `data-import-${context.runId}-issues.csv`)
    },
  })

  function applyIssueFilters(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    const rowText = issueRowDraft.trim()
    const rowNumber = rowText ? Number(rowText) : undefined
    if (rowText && (!Number.isInteger(rowNumber) || rowNumber! < 1 || rowNumber! > (run.data?.sourceRecordCount ?? 100000))) {
      setIssueFilterError('Enter a row number within this file.')
      return
    }
    setIssueFilterError('')
    setIssueFilters({
      ...(issueCodeDraft.trim() ? { code: issueCodeDraft.trim() } : {}),
      ...(issueSeverityDraft ? { severity: issueSeverityDraft } : {}),
      ...(rowNumber ? { recordNumber: rowNumber } : {}),
      ...(issueColumnDraft.trim() ? { fieldKey: issueColumnDraft.trim() } : {}),
    })
    setIssueAfter(undefined)
    setIssueHistory([])
  }

  function saveCurrentMapping(event: React.FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (!reviewContext || run.isFetching || !allows('EDIT_MAPPING') || !template.data
      || !mappingIsComplete(columns, template.data.requiredFields ?? [])) return
    saveMapping.mutate({ context: reviewContext, body: {
      columns: columns.map(column => ({ sourceColumn: column.sourceColumn, ignored: column.ignored,
        ...(column.ignored ? {} : { targetField: column.targetField }) })),
      dateFormat: (dateFormat || 'NONE') as 'NONE' | 'ISO_8601',
      quantityFormat: (quantityFormat || 'NONE') as 'NONE' | 'INTEGER_EA',
    } })
  }

  if (run.isPending) return <StateMessage state="loading" title="Loading import run" description="Recovering the saved file, current mapping and server status." />
  if (run.isError || !run.data) return <div className="space-y-4"><StateMessage state="unavailable" title="Import run unavailable" description={errorMessage(run.error)} /><Button variant="outline" onClick={() => { void run.refetch() }}>Check access and run status again</Button><AppLink href={`/organizations/${organizationId}/data-imports`} className="inline-flex text-primary underline">Back to data imports</AppLink></div>

  const currentRun = run.data
  const activationIntent: components['schemas']['ActivateImportRequest'] | null = reviewContext?.previewDigest
    && reviewContext.previewManifestId && reviewContext.runVersion !== null && reviewCurrent
    && (reviewContext.dataset !== 'OPENING_STOCK' || reviewContext.countManifestId && reviewContext.approvalId)
    ? {
      manifestId: reviewContext.previewManifestId,
      expectedPreviewSha256: reviewContext.previewDigest,
      expectedRunVersion: reviewContext.runVersion,
      ...(reviewContext.dataset === 'OPENING_STOCK'
        ? { countManifestId: reviewContext.countManifestId!, approvalId: reviewContext.approvalId! } : {}),
    } : null
  const importLabel = importDatasets.find(item => item.value === dataset)?.label ?? 'Import'
  const requiredFields = template.data?.requiredFields ?? []
  const canonicalFields = (template.data?.fields ?? []).flatMap(field => field.key ? [{ ...field, key: field.key }] : [])
  const canEditMapping = allows('EDIT_MAPPING') && canEditImportMapping(status)
  const hasCurrentPreview = canReadPreview && Boolean(currentRun.previewSha256)
  const warningCount = reviewContext?.warningCount ?? currentRun.warningCount ?? 0
  const canApproveCutover = allows('APPROVE_CUTOVER')
  const abortAllowed = allows('ABORT') && Boolean(status && !isTerminalImportStatus(status))
  const previewItems = preview.data?.items ?? []

  return <div className="space-y-9">
    <AppLink href={`/organizations/${organizationId}/data-imports`} className="inline-flex text-sm text-primary underline">Back to data imports</AppLink>
    <header className="space-y-3">
      <p className="text-xs font-semibold uppercase tracking-[0.18em] text-primary">{importLabel} · durable run</p>
      <div className="flex flex-wrap items-center gap-3"><h2 className="break-words text-3xl font-semibold tracking-tight">{currentRun.fileName ?? 'Import run'}</h2><span className="rounded-full border border-border px-3 py-1 text-sm font-medium">{status ?? 'Unknown status'}</span></div>
      <p className="max-w-3xl leading-relaxed text-muted-foreground">{statusDescription(status)}</p>
      <p className="break-all font-mono text-xs text-muted-foreground">Operation ID: {runId}</p>
    </header>

    <section aria-labelledby="run-scope-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6">
      <h3 id="run-scope-heading" className="text-xl font-semibold">Saved scope and source</h3>
      <dl className="grid gap-4 text-sm sm:grid-cols-2 lg:grid-cols-4"><Fact label="Import type" value={importLabel} /><Fact label="Store scope" value={currentRun.storeId ?? 'Organization-wide'} /><Fact label="Source ID" value={currentRun.sourceId ?? 'Unavailable'} /><Fact label="Schema and mapping" value={`v${template.data?.schemaVersion ?? '—'} · mapping r${mappingRevision || '—'}`} /><Fact label="Rows" value={`${currentRun.sourceRecordCount ?? 0}`} /><Fact label="Validation revision" value={validationRevision ? `r${validationRevision}` : 'Not validated'} /><Fact label="Saved preview" value={currentRun.previewSha256 ?? 'No preview'} /><Fact label="Physical reconciliation" value={currentRun.reconciliationRunId ?? 'Not applicable'} /></dl>
      {currentRun.failureCode && <p role="alert" className="rounded-xl border border-destructive/40 p-4 text-sm">Server failure code: {currentRun.failureCode}. {currentRun.failureCode === 'IMPORT_RUN_EXPIRED' ? 'Create a new import run from the source file; this run remains available for audit.' : 'Review the saved run and its validation records before deciding to correct the source.'}</p>}
      {currentRun.retryStatus && <p role="status" className="rounded-xl border border-border p-4 text-sm">Recovery target saved by the server: {currentRun.retryStatus}. Use only the exact saved run and preview for recovery.</p>}
      <div className="flex flex-wrap gap-3 text-sm"><AppLink href={`/organizations/${organizationId}/catalog`} className="text-primary underline">Open catalog</AppLink><AppLink href={`/organizations/${organizationId}/stores`} className="text-primary underline">Open stores and configuration</AppLink>{currentRun.storeId && <><AppLink href={`/organizations/${organizationId}/stores/${currentRun.storeId}`} className="text-primary underline">Open this store</AppLink><AppLink href={`/organizations/${organizationId}/stores/${currentRun.storeId}/inventory`} className="text-primary underline">Open Inventory Explorer</AppLink></>}</div>
    </section>

    {currentRun.rows && currentRun.rows.length > 0 && <section aria-labelledby="source-samples-heading" className="space-y-4">
      <h3 id="source-samples-heading" className="text-xl font-semibold">Uploaded source rows</h3>
      <p className="text-sm text-muted-foreground">A bounded sample from the server is shown for mapping review. The complete file stays on the server and is never copied to browser storage.</p>
      <ul className="space-y-3">{currentRun.rows.slice(0, 5).map(row => <li key={row.recordNumber} className="rounded-xl border border-border bg-card p-4"><h4 className="font-medium">Source row {row.recordNumber}</h4><dl className="mt-3 grid min-w-0 gap-x-5 gap-y-2 sm:grid-cols-2">{(currentRun.headers ?? []).map(header => <div key={header} className="min-w-0"><dt className="break-all text-xs text-muted-foreground">{header}</dt><dd className="mt-1 break-words text-sm [overflow-wrap:anywhere]">{row.values?.[header] ?? 'Empty'}</dd></div>)}</dl></li>)}</ul>
      {currentRun.hasMore && <p className="text-sm text-muted-foreground">More source rows exist. Mapping and validation use the full saved file through bounded server pages.</p>}
    </section>}
    {(currentRun.sourceRecordCount ?? 0) > 0 && currentRun.rows?.length === 0
      && !allows('READ_RAW_ROWS') && <p role="status" className="rounded-xl border border-border p-4 text-sm text-muted-foreground">This account can review run status and validation outcomes but does not have permission to read source rows.</p>}

    <section aria-labelledby="mapping-heading" className="space-y-5 rounded-2xl border border-border bg-card p-5 sm:p-6">
      <div><h3 id="mapping-heading" className="text-xl font-semibold">Column mapping</h3><p className="mt-2 text-sm text-muted-foreground">Map every source column or explicitly mark it ignored. Required canonical fields must have one source column. Changing the mapping invalidates prior validation, preview and confirmation.</p></div>
      {!allows('EDIT_MAPPING') && canEditImportMapping(status) && <p role="status" className="text-sm text-muted-foreground">This account can review the mapping but cannot change it. Ask a store import operator or Org Admin to save a new mapping revision.</p>}
      {template.isPending || mappingRevision > 0 && mapping.isPending ? <StateMessage state="loading" title="Loading saved mapping" description="Reading the exact server mapping revision." />
        : template.isError || mapping.isError ? <div role="alert" className="text-sm text-destructive">{errorMessage(template.error ?? mapping.error)}</div>
          : currentRun.headers?.length ? <form className="space-y-5" onSubmit={saveCurrentMapping}>
            <div className="space-y-3">{columns.map((column, index) => {
              const usedTargets = new Set(columns.filter((_, other) => other !== index && !columns[other].ignored).map(item => item.targetField))
              const sample = currentRun.rows?.[0]?.values?.[column.sourceColumn]
              return <div key={column.sourceColumn} className="grid gap-3 rounded-xl border border-border p-4 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)] sm:items-end">
                <div className="min-w-0"><p className="break-all font-mono text-sm font-semibold">{column.sourceColumn}</p><p className="mt-2 break-words text-sm text-muted-foreground">Sample: {sample === undefined || sample === '' ? 'Empty' : sample}</p></div>
                <label className="text-sm font-medium">Canonical target<select value={column.ignored ? '__ignore' : column.targetField} disabled={!canEditMapping} onChange={event => {
                  const value = event.target.value
                  updateMappingDraft({ columns: columns.map((item, itemIndex) => itemIndex === index
                    ? { ...item, ignored: value === '__ignore', targetField: value === '__ignore' ? '' : value } : item) })
                }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2.5 text-base"><option value="">Choose target…</option><option value="__ignore">Ignore this source column</option><optgroup label="Canonical fields">{canonicalFields.map(field => <option key={field.key} value={field.key} disabled={usedTargets.has(field.key)}>{field.key}{field.required ? ' · required' : ' · optional'}{field.kind ? ` — ${formatImportKind(field.kind)}` : ''}</option>)}</optgroup></select></label>
                {column.ignored && <p className="sm:col-span-2 text-sm" role="status">This source column will be deliberately ignored.</p>}
              </div>
            })}</div>
            {template.data?.fields?.some(field => field.kind === 'DATE' || field.kind === 'DATE_LABEL') && <label className="block text-sm font-medium">Date format<select value={dateFormat} disabled={!canEditMapping} onChange={event => { updateMappingDraft({ dateFormat: event.target.value as typeof dateFormat }) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base"><option value="">Choose a date format</option><option value="ISO_8601">ISO 8601 only</option></select><span className="mt-2 block font-normal text-muted-foreground">Calendar values keep their business meaning. The server does not infer timezone or missing precision.</span></label>}
            {template.data?.fields?.some(field => field.kind === 'QUANTITY_EA') && <label className="block text-sm font-medium">Quantity format<select value={quantityFormat} disabled={!canEditMapping} onChange={event => { updateMappingDraft({ quantityFormat: event.target.value as typeof quantityFormat }) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base"><option value="">Choose a quantity format</option><option value="INTEGER_EA">Whole EA units only</option></select><span className="mt-2 block font-normal text-muted-foreground">Fractional quantities and rounding are rejected.</span></label>}
            {requiredFields.length > 0 && <p className="text-sm text-muted-foreground">Required fields: {requiredFields.join(', ')}</p>}
            {mapping.data?.mappingSha256 && <p className="break-all font-mono text-xs text-muted-foreground">Saved mapping SHA-256: {mapping.data.mappingSha256}</p>}
            {canEditMapping && <Button type="submit" disabled={saveMapping.isPending || !mappingIsComplete(columns, requiredFields) || !dateFormat || !quantityFormat}>{saveMapping.isPending ? 'Saving mapping…' : mappingRevision ? 'Save new mapping revision' : 'Save mapping'}</Button>}
            {saveMapping.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(saveMapping.error)} Review conflicts and current access before retrying.</p>}
          </form> : <StateMessage state="unavailable" title="Source columns unavailable" description="This run has no saved CSV headers. Upload a corrected file as a new import." />}
    </section>

    {mappingRevision > 0 && status === 'MAPPED' && <section aria-labelledby="validation-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6"><h3 id="validation-heading" className="text-xl font-semibold">Validate the saved mapping</h3><p className="text-sm text-muted-foreground">Validation reads the complete staged file in bounded server pages and does not write canonical business data.</p>{allows('VALIDATE') ? <Button onClick={() => { if (reviewContext && !run.isFetching) validate.mutate(reviewContext) }} disabled={validate.isPending || mapping.isPending || run.isFetching}>{validate.isPending ? 'Server validation in progress…' : 'Validate import'}</Button> : <p role="status" className="text-sm text-muted-foreground">This account can inspect the run but cannot validate it. Ask an authorized import operator to continue.</p>}{validate.isPending && <p role="status" className="text-sm text-muted-foreground">The server is processing the saved rows. This request can take up to the configured validation window.</p>}{validate.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(validate.error)} Check the durable run status before retrying validation.</p>}</section>}

    {validationIsCurrent && validationRevision > 0 && <section aria-labelledby="issues-heading" className="space-y-5 rounded-2xl border border-border bg-card p-5 sm:p-6">
      <div className="flex flex-wrap items-start justify-between gap-4"><div><h3 id="issues-heading" className="text-xl font-semibold">Validation issues</h3><p className="mt-2 text-sm text-muted-foreground">Server totals: {currentRun.blockingCount ?? 0} blocking issues and {currentRun.warningCount ?? 0} warnings. Pages below use immutable validation revision {validationRevision}.</p></div>{issues.data && allows('DOWNLOAD_ISSUE_REPORT') && <Button type="button" variant="outline" disabled={report.isPending || run.isFetching} onClick={() => { if (reviewContext && !run.isFetching) report.mutate({ context: reviewContext, query: issueQuery }) }}>{report.isPending ? 'Preparing report…' : 'Download filtered CSV page'}</Button>}</div>
      <form className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4" onSubmit={applyIssueFilters}>
        <label className="text-sm font-medium">Issue code<input value={issueCodeDraft} maxLength={80} pattern="[A-Z][A-Z0-9_]{0,79}" onChange={event => { setIssueCodeDraft(event.target.value.toUpperCase()) }} placeholder="CODE_NAME" className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2" /></label>
        <label className="text-sm font-medium">Severity<select value={issueSeverityDraft} onChange={event => { setIssueSeverityDraft(event.target.value as typeof issueSeverityDraft) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2"><option value="">All severities</option><option value="ERROR">Blocking error</option><option value="WARNING">Warning</option></select></label>
        <label className="text-sm font-medium">Source row<input type="number" min={1} max={currentRun.sourceRecordCount ?? 100000} value={issueRowDraft} onChange={event => { setIssueRowDraft(event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2" /></label>
        <label className="text-sm font-medium">Column key<input value={issueColumnDraft} maxLength={80} pattern="[a-z][a-z0-9_]{0,79}" onChange={event => { setIssueColumnDraft(event.target.value) }} placeholder="field_name" className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2" /></label>
        <div className="flex flex-wrap gap-3 sm:col-span-2 lg:col-span-4"><Button type="submit">Apply issue filters</Button><Button type="button" variant="outline" onClick={() => { setIssueCodeDraft(''); setIssueSeverityDraft(''); setIssueRowDraft(''); setIssueColumnDraft(''); setIssueFilters({}); setIssueAfter(undefined); setIssueHistory([]); setIssueFilterError('') }}>Clear filters</Button></div>
      </form>
      {issueFilterError && <p role="alert" className="text-sm text-destructive">{issueFilterError}</p>}
      {issues.isPending ? <StateMessage state="loading" title="Loading validation issues" description="Reading one bounded page from the saved validation revision." />
        : issues.isError ? <div role="alert" className="text-sm text-destructive">{errorMessage(issues.error)} The current mapping or access may have changed; reload the run before continuing.</div>
          : (issues.data?.items?.length ?? 0) === 0 ? <StateMessage state="empty" title="No matching issues" description="There are no issues for this page and filter. The run totals above remain authoritative." />
            : <ul className="space-y-3">{issues.data?.items?.map(issue => <li key={issue.id} className="rounded-xl border border-border p-4"><div className="flex flex-wrap items-center gap-2"><strong className="break-all">{issue.code}</strong><span className="rounded-full border border-border px-2 py-0.5 text-xs">{issue.severity === 'WARNING' ? 'Warning' : 'Blocking error'}</span><span className="text-sm text-muted-foreground">row {issue.recordNumber} · {issue.fieldKey ?? 'file'}</span></div><p className="mt-2 text-sm">{issue.safeMessage}</p></li>)}</ul>}
      {issues.data && <nav aria-label="Validation issue pages" className="flex flex-wrap gap-3"><Button type="button" variant="outline" disabled={issueHistory.length === 0 || issues.isFetching} onClick={() => { const nextHistory = [...issueHistory]; setIssueAfter(nextHistory.pop()); setIssueHistory(nextHistory) }}>Previous issues</Button><Button type="button" variant="outline" disabled={!issues.data.hasMore || issues.isFetching} onClick={() => { if (!issues.data?.nextAfterIssueId) return; setIssueHistory(current => [...current, issueAfter]); setIssueAfter(issues.data.nextAfterIssueId) }}>Next issues</Button></nav>}
      {report.data?.hasMore && <p role="status" className="text-sm">The downloaded CSV is capped at 500 matching issues. Use the issue page controls or add a filter to review more.</p>}
      {report.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(report.error)}</p>}
      <div className="flex flex-wrap gap-4 text-sm"><AppLink href={`/organizations/${organizationId}/catalog`} className="text-primary underline">Review catalog and classifications</AppLink><AppLink href={`/organizations/${organizationId}/stores`} className="text-primary underline">Review stores and locations</AppLink></div>
    </section>}

    {['VALIDATED', 'VALIDATED_WITH_WARNINGS'].includes(status ?? '') && <section aria-labelledby="preview-heading" className="space-y-5 rounded-2xl border border-border bg-card p-5 sm:p-6">
      <div><h3 id="preview-heading" className="text-xl font-semibold">Create a durable preview</h3><p className="mt-2 text-sm text-muted-foreground">The server resolves current canonical identities and binds every planned effect to an immutable manifest. No business data is written at this step.</p></div>
      {dataset === 'OPENING_STOCK' && <div className="space-y-4 rounded-xl border border-border p-4">
        <h4 className="font-semibold">Physical opening count evidence</h4>
        {store.isError ? <p role="alert" className="text-sm text-destructive">{errorMessage(store.error)}</p> : <p className="text-sm">Store timezone: <strong>{store.data?.zoneId ?? 'Loading store configuration'}</strong>. The entered offset must match this IANA timezone at the chosen instant.</p>}
        {currentRun.storeId && <AppLink href={`/organizations/${organizationId}/stores/${currentRun.storeId}`} className="text-sm text-primary underline">Review required store and storage-location setup</AppLink>}
        <div className="grid gap-4 sm:grid-cols-2"><label className="text-sm font-medium">Evidence document type<input required maxLength={32} value={sourceDocumentType} onChange={event => { setSourceDocumentType(event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2" /></label><label className="text-sm font-medium">Evidence reference<input required maxLength={200} value={sourceDocumentReference} onChange={event => { setSourceDocumentReference(event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2" /></label><label className="text-sm font-medium sm:col-span-2">Cutover instant with explicit offset<input required value={cutoverAt} onChange={event => { setCutoverAt(event.target.value) }} placeholder="YYYY-MM-DDTHH:mm:ss+01:00" className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2 font-mono" /><span className="mt-2 block font-normal text-muted-foreground">Use an ISO 8601 instant with the offset valid for the store timezone. Do not enter an assumed midnight.</span></label></div>
        <p className="text-sm">The preview requires an explicit complete physical scope. Zero counted units remain different from a missing count row.</p>
      </div>}
      {allows('CREATE_PREVIEW') ? <Button onClick={() => {
        if (!reviewContext || run.isFetching) return
        const body: components['schemas']['PreviewRequest'] = dataset === 'OPENING_STOCK'
          ? { openingCountEvidence: { sourceDocumentType: sourceDocumentType.trim(),
            sourceDocumentReference: sourceDocumentReference.trim(), cutoverAt: cutoverAt.trim(), completePhysicalScope: true } }
          : dataset === 'STORES' ? { storeCreationMode: 'IMPORT_ONBOARDING' } : {}
        createPreview.mutate({ context: reviewContext, body })
      }} disabled={createPreview.isPending || run.isFetching || currentRun.blockingCount !== 0 || dataset === 'OPENING_STOCK' && (!sourceDocumentReference.trim() || !cutoverAt.trim() || store.isPending)}>{createPreview.isPending ? 'Building server preview…' : 'Create exact preview'}</Button>
        : (currentRun.blockingCount ?? 0) > 0 ? <><Button type="button" disabled>Create exact preview</Button><p role="status" className="text-sm text-muted-foreground">Resolve all blocking validation issues before creating a preview.</p></>
          : <p role="status" className="text-sm text-muted-foreground">This account can review validation but cannot create a preview. Ask an authorized import operator to continue.</p>}
      {createPreview.isPending && <p role="status" className="text-sm text-muted-foreground">The server is resolving and hashing the full manifest. This may take up to the configured processing window.</p>}
      {createPreview.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(createPreview.error)} Reload the run and validation issues before creating another preview.</p>}
    </section>}

    {hasCurrentPreview && <section aria-labelledby="preview-review-heading" className="space-y-5 rounded-2xl border border-border bg-card p-5 sm:p-6">
      <div><h3 id="preview-review-heading" className="text-xl font-semibold">Review exact preview</h3><p className="mt-2 break-all font-mono text-xs text-muted-foreground">Preview SHA-256: {preview.data?.previewSha256 ?? currentRun.previewSha256}</p></div>
      {preview.isPending ? <StateMessage state="loading" title="Loading preview page" description="Reading the current manifest and one bounded page of resolved rows." />
        : preview.isError ? <div role="alert" className="text-sm text-destructive">{errorMessage(preview.error)} The preview may be stale. Recheck the run and mapping.</div>
          : preview.data && <>
            <dl className="grid gap-4 text-sm sm:grid-cols-2 lg:grid-cols-4"><Fact label="Rows" value={preview.data.recordCount} /><Fact label="Planned creates" value={preview.data.createCount} /><Fact label="Planned reuses" value={preview.data.reuseCount} /><Fact label="Warnings" value={warningCount} /><Fact label="Normalized SHA-256" value={preview.data.normalizedSha256} /></dl>
            <dl className="grid gap-3 rounded-xl bg-muted/40 p-4 sm:grid-cols-2">{readManifestFacts(preview.data.manifestJson).map(([label, value]) => <Fact key={label} label={label} value={value} />)}</dl>
            <h4 className="font-semibold">Resolved preview rows</h4>
            {previewItems.length === 0 ? <StateMessage state="empty" title="No rows on this page" description="The selected page contains no preview rows." /> : <ul className="space-y-3">{previewItems.map(row => <li key={row.recordNumber} className="rounded-xl border border-border p-4"><div className="flex flex-wrap items-center justify-between gap-2"><strong>Row {row.recordNumber}</strong><span className="rounded-full border border-border px-2 py-1 text-xs">{row.plannedAction}</span></div><dl className="mt-3 grid min-w-0 gap-3 sm:grid-cols-2">{Object.entries(row.canonicalValues ?? {}).map(([key, value]) => <Fact key={key} label={key} value={value} />)}</dl><details className="mt-3"><summary className="cursor-pointer text-sm font-medium">Resolved identity and evidence</summary><dl className="mt-3 grid min-w-0 gap-3 sm:grid-cols-2">{Object.entries(row.resolution ?? {}).map(([key, value]) => <Fact key={key} label={key} value={displayValue(value)} />)}</dl></details></li>)}</ul>}
            <nav aria-label="Preview row pages" className="flex flex-wrap gap-3"><Button type="button" variant="outline" disabled={previewHistory.length === 0 || preview.isFetching} onClick={() => { const nextHistory = [...previewHistory]; setPreviewAfter(nextHistory.pop() ?? 0); setPreviewHistory(nextHistory) }}>Previous preview rows</Button><Button type="button" variant="outline" disabled={!preview.data.hasMore || preview.isFetching} onClick={() => { setPreviewHistory(current => [...current, previewAfter]); setPreviewAfter(preview.data?.nextAfterRecordNumber ?? previewAfter) }}>Next preview rows</Button></nav>
            {warningCount > 0 && allows('CONFIRM_PREVIEW') && <label className="flex items-start gap-3 rounded-xl border border-border p-4 text-sm"><input type="checkbox" checked={hasConsent('warningAcknowledged')} disabled={!reviewCurrent || run.isFetching} onChange={event => { updateConsent('warningAcknowledged', event.target.checked) }} className="mt-1 size-4" /><span>I reviewed the {warningCount} warning(s) attached to this exact preview.</span></label>}
            {status === 'PREVIEWED' && allows('CONFIRM_PREVIEW') && <>
              <label className="flex items-start gap-3 rounded-xl border border-border p-4 text-sm"><input type="checkbox" checked={hasConsent('previewConfirmed')} disabled={!reviewCurrent || run.isFetching} onChange={event => { updateConsent('previewConfirmed', event.target.checked) }} className="mt-1 size-4" /><span>I reviewed this exact preview digest, scope and planned effects and confirm this import.</span></label>
              <Button onClick={() => {
                if (!reviewContext || !reviewCurrent || run.isFetching || !hasConsent('previewConfirmed')
                  || warningCount > 0 && !hasConsent('warningAcknowledged')) return
                confirmPreview.mutate({ context: reviewContext, acknowledgeWarnings: warningCount > 0 })
              }} disabled={confirmPreview.isPending || !reviewCurrent || run.isFetching || !hasConsent('previewConfirmed') || warningCount > 0 && !hasConsent('warningAcknowledged')}>{confirmPreview.isPending ? 'Confirming exact preview…' : 'Confirm this preview'}</Button>
              {confirmPreview.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(confirmPreview.error)}</p>}
            </>}
            {status === 'PREVIEWED' && currentRun.previewConfirmed && dataset === 'OPENING_STOCK' && !allows('APPROVE_CUTOVER') && <p role="status" className="text-sm text-muted-foreground">A different person with current store cutover approval access must approve this count. Count authors and preview confirmers cannot approve their own work.</p>}
          </>}
      {currentRun.previewConfirmed && dataset === 'OPENING_STOCK' && status === 'PREVIEWED' && canApproveCutover && <div className="space-y-4 rounded-xl border border-border p-4"><h4 className="font-semibold">Independent cutover approval</h4><p className="text-sm text-muted-foreground">A different authorized person must approve the exact physical count. The server verifies current grants and prevents the counter or preview confirmer from approving their own work.</p><label className="flex items-start gap-3 text-sm"><input type="checkbox" checked={hasConsent('cutoverApproved')} disabled={!reviewCurrent || run.isFetching} onChange={event => { updateConsent('cutoverApproved', event.target.checked) }} className="mt-1 size-4" /><span>I reviewed the complete count and approve the exact saved preview digest.</span></label><Button onClick={() => { if (reviewContext && reviewCurrent && !run.isFetching && hasConsent('cutoverApproved')) approveCutover.mutate(reviewContext) }} disabled={approveCutover.isPending || !reviewCurrent || run.isFetching || !hasConsent('cutoverApproved')}>{approveCutover.isPending ? 'Saving independent approval…' : 'Approve opening cutover'}</Button>{approveCutover.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(approveCutover.error)}</p>}</div>}
      {status === 'READY_TO_COMMIT' && allows('ACTIVATE') && <div className="space-y-4 border-t border-border pt-5"><label className="flex items-start gap-3 text-sm"><input type="checkbox" checked={hasConsent('activationConfirmed')} disabled={!reviewCurrent || run.isFetching || !activationIntent} onChange={event => { updateConsent('activationConfirmed', event.target.checked) }} className="mt-1 size-4" /><span>I reviewed the confirmed manifest and authorize activation of this exact run.</span></label><Button onClick={() => { if (reviewContext && activationIntent && reviewCurrent && !run.isFetching && hasConsent('activationConfirmed')) activate.mutate({ context: reviewContext, intent: activationIntent }) }} disabled={activate.isPending || !reviewCurrent || run.isFetching || !hasConsent('activationConfirmed') || !activationIntent}>{activate.isPending ? 'Activating exact import…' : 'Activate confirmed import'}</Button>{activate.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(activate.error)} Check the durable run status before any retry.</p>}</div>}
      {status === 'READY_TO_COMMIT' && !allows('ACTIVATE') && <p role="status" className="border-t border-border pt-5 text-sm text-muted-foreground">This account cannot activate the saved run. Opening stock requires a different, currently authorized cutover approver; other imports require current import write access.</p>}
      {status === 'READY_TO_COMMIT' && activate.isPending && <p role="status" className="text-sm text-muted-foreground">The server is committing the exact preview. Keep this operation ID for recovery if the connection closes.</p>}
    </section>}

    {recoveryNotice && <section role="alert" className="space-y-3 rounded-xl border border-destructive/40 p-4"><h3 className="font-semibold">Activation response could not be confirmed</h3><p className="text-sm">The request may have completed on the server. Reload the durable status and use the exact saved operation to recover its outcome.</p><Button type="button" variant="outline" onClick={() => { void run.refetch() }}>Check durable run status</Button></section>}
    {status === 'DUPLICATE' && <section aria-labelledby="duplicate-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6"><div><h3 id="duplicate-heading" className="text-xl font-semibold">Equivalent import already activated</h3><p className="mt-2 text-sm text-muted-foreground">This run matched a successful activation for the same source and scope. It did not create another business activation or event.</p></div>{currentRun.duplicateOfRunId && <AppLink href={`/organizations/${organizationId}/data-imports/runs/${currentRun.duplicateOfRunId}`} className="inline-flex text-primary underline">Open original activated run</AppLink>}{allows('RECOVER_ACTIVATION_OUTCOME') && <Button type="button" variant="outline" disabled={recoverOutcome.isPending || run.isFetching} onClick={() => { if (reviewContext && !run.isFetching) recoverOutcome.mutate(reviewContext) }}>{recoverOutcome.isPending ? 'Reading original outcome…' : 'Read original activation outcome'}</Button>}{!allows('RECOVER_ACTIVATION_OUTCOME') && <p role="status" className="text-sm text-muted-foreground">Current access does not allow reading the original activation outcome.</p>}{recoverOutcome.data && <ActivationFacts outcome={recoverOutcome.data.outcome ?? {}} previewDigest={recoverOutcome.data.previewSha256} replay={false} />}{recoverOutcome.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(recoverOutcome.error)} The original outcome is unavailable with current access.</p>}</section>}
    {(status === 'COMMITTED' || status === 'RECONCILED') && <section aria-labelledby="activation-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6"><div><h3 id="activation-heading" className="text-xl font-semibold">Committed business outcome</h3><p className="mt-2 text-sm text-muted-foreground">Business activation and Kafka event delivery are separate durable states.</p></div>{allows('RECOVER_ACTIVATION_OUTCOME') && <Button variant="outline" disabled={recoverOutcome.isPending || run.isFetching} onClick={() => { if (reviewContext && !run.isFetching) recoverOutcome.mutate(reviewContext) }}>{recoverOutcome.isPending ? 'Recovering saved outcome…' : 'Recover saved activation outcome'}</Button>}{!allows('RECOVER_ACTIVATION_OUTCOME') && <p role="status" className="text-sm text-muted-foreground">This account can read the run but cannot access its committed outcome.</p>}{(recoverOutcome.data ?? activate.data) && <ActivationFacts outcome={(recoverOutcome.data ?? activate.data)?.outcome ?? {}} previewDigest={(recoverOutcome.data ?? activate.data)?.previewSha256} replay={(recoverOutcome.data ?? activate.data)?.idempotentReplay} />}{recoverOutcome.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(recoverOutcome.error)} The committed outcome could not be read with current access.</p>}{delivery.isPending ? <StateMessage state="loading" title="Checking event delivery" description="Reading the separate outbox delivery state." /> : delivery.isError ? <p role="alert" className="text-sm text-destructive">Activation is committed, but event delivery status could not be read. {errorMessage(delivery.error)}</p> : delivery.data && <DeliveryStatus delivery={delivery.data} />}{currentRun.reconciliationRunId && <p className="text-sm">Reconciliation run: <span className="break-all font-mono">{currentRun.reconciliationRunId}</span></p>}{currentRun.storeId && <AppLink href={`/organizations/${organizationId}/stores/${currentRun.storeId}/inventory`} className="inline-flex text-primary underline">Refresh actual canonical inventory</AppLink>}<p className="text-sm text-muted-foreground">Later corrections use normal catalog, lot, sales-history or inventory workflows with cited evidence. Replaying an import does not correct committed data.</p></section>}

    {abortAllowed && <section aria-labelledby="abort-heading" className="space-y-4 rounded-2xl border border-border p-5"><h3 id="abort-heading" className="text-lg font-semibold">Abort this run</h3><p className="text-sm text-muted-foreground">Aborting is available only before activation starts. It preserves the source and validation history and cannot undo committed business data.</p><label className="flex items-start gap-3 text-sm"><input type="checkbox" checked={hasConsent('abortConfirmed')} disabled={run.isFetching} onChange={event => { updateConsent('abortConfirmed', event.target.checked) }} className="mt-1 size-4" /><span>I confirm that this run should be aborted before activation.</span></label><Button variant="destructive" disabled={!hasConsent('abortConfirmed') || abort.isPending || run.isFetching} onClick={() => { if (reviewContext && !run.isFetching && hasConsent('abortConfirmed')) abort.mutate(reviewContext) }}>{abort.isPending ? 'Saving abort…' : 'Abort import run'}</Button>{abort.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(abort.error)} The run status may have changed; reload before choosing another action.</p>}</section>}
    {abort.data?.idempotentReplay && <p role="status" className="text-sm">This run was already aborted. The server returned its saved outcome.</p>}
    {status === 'ABORTED' && <StateMessage state="empty" title={currentRun.failureCode === 'IMPORT_RUN_EXPIRED' ? 'Import expired' : 'Import aborted'} description={currentRun.failureCode === 'IMPORT_RUN_EXPIRED' ? 'This run expired after inactivity. Create a new import run from the source file; the original run and audit history remain available.' : 'The server preserved the original run, source file and audit history. Activation is no longer available.'} />}
    {status === 'FAILED_RECOVERABLE' && <section className="rounded-xl border border-border p-4"><h3 className="font-semibold">Recovery required</h3><p className="mt-2 text-sm">The server recorded a recoverable operation state. Target: {currentRun.retryStatus ?? 'unknown'}. Review the original run and contact an authorized operator if the exact retry is not offered.</p></section>}
  </div>
}

function Fact({ label, value }: { label: string, value?: string | number | null }) {
  return <div className="min-w-0"><dt className="text-xs text-muted-foreground">{label}</dt><dd className="mt-1 break-words text-sm [overflow-wrap:anywhere]">{value ?? 'Not supplied'}</dd></div>
}

function mappingIsComplete(columns: ColumnDraft[], requiredFields: string[]) {
  const assigned = columns.filter(column => !column.ignored).map(column => column.targetField)
  return columns.length > 0 && columns.every(column => column.ignored || Boolean(column.targetField))
    && new Set(assigned).size === assigned.length && requiredFields.every(field => assigned.includes(field))
}

function displayValue(value: unknown) {
  if (typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean') return String(value)
  if (value === null) return 'Not supplied'
  try { return JSON.stringify(value) } catch { return 'Details unavailable' }
}

function ActivationFacts({ outcome, previewDigest, replay }: { outcome: Record<string, unknown>, previewDigest?: string, replay?: boolean }) {
  const fields = ['dataset', 'recordCount', 'createdCount', 'reusedCount', 'observationCount', 'openingBalanceCount', 'physicalUnits', 'storeCreationMode', 'manifestId', 'auditEntryId', 'approvalId', 'reconciliationRunId', 'reconciliationSeverity', 'normalizedSha256']
  return <div className="space-y-3"><p role="status" className="text-sm">Server returned the saved activation outcome{replay ? ' (exact replay)' : ''}.</p><p className="break-all font-mono text-xs">Preview SHA-256: {previewDigest ?? 'Not supplied'}</p><dl className="grid gap-3 rounded-xl bg-muted/40 p-4 sm:grid-cols-2">{fields.filter(field => field in outcome).map(field => <Fact key={field} label={field} value={displayValue(outcome[field])} />)}</dl></div>
}

function DeliveryStatus({ delivery }: { delivery: components['schemas']['DataImportEventDelivery'] }) {
  return <section aria-labelledby="delivery-heading" className="space-y-3 rounded-xl border border-border p-4"><h4 id="delivery-heading" className="font-semibold">Kafka event delivery</h4><dl className="grid gap-3 sm:grid-cols-2"><Fact label="Business status" value={delivery.businessStatus} /><Fact label="Delivery status" value={delivery.deliveryStatus} /><Fact label="Attempt count" value={delivery.attemptCount} /><Fact label="Event ID" value={delivery.eventId} /><Fact label="Published at" value={delivery.publishedAt} /><Fact label="Next attempt" value={delivery.nextAttemptAt} /><Fact label="Last safe error code" value={delivery.lastErrorCode} /></dl><p className="text-sm text-muted-foreground">A pending or retrying event does not roll back committed business data.</p></section>
}

function downloadBlob(blob: Blob, filename: string) {
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = filename
  link.click()
  window.setTimeout(() => { URL.revokeObjectURL(url) }, 1000)
}
