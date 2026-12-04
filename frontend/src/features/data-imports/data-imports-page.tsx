import { useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useNavigate, useParams } from '@tanstack/react-router'
import { AppLink } from '@/components/app-link'
import { StateMessage } from '@/components/state-message'
import { Button } from '@/components/ui/button'
import { ApiError, errorMessage } from '@/api/client'
import { getEffectivePermissions } from '@/api/organizations'
import { listStores } from '@/api/stores'
import {
  clearImportUploadIntent, matchesImportUploadIntent, newImportUploadIntent, prepareImportUpload,
  readImportUploadIntent, saveImportUploadIntent, UploadFileEncodingError, UploadIntentMismatchError, UploadOutcomeUnknownError,
} from '@/api/data-import-upload-intent'
import { OrganizationPage } from '../organizations/organization-page'
import { useOrganization } from '../organizations/organization-context'
import { useTenantKey, useTenantRequests } from '../organizations/tenant-requests'
import { CsvFileDropzone } from './csv-file-dropzone'
import {
  type DataImportSource, type DataImportTemplate, type ImportDataset, type ImportRunStatus,
  listImportRuns, listImportSources, getImportTemplate, registerImportSource, uploadImportCsv,
} from '@/api/data-imports'
import { formatImportKind, importDatasets, isImportSourceInScope, isStoreScoped } from './data-import-utils'

const sourceKinds = ['POS', 'ERP', 'SPREADSHEET', 'MANUAL_EXPORT', 'OTHER'] as const

type UploadSubmission = Readonly<{
  actorId: string
  organizationId: string
  sourceId: string
  dataset: ImportDataset
  storeId: string | null
  delimiter: 'COMMA' | 'SEMICOLON'
  file: File
  maximumUploadBytes: number
  signal: AbortSignal
}>

export function DataImportsPage() {
  const { organizationId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && <DataImportWorkspace organizationId={organizationId} />}</OrganizationPage>
}

function DataImportWorkspace({ organizationId }: { organizationId: string }) {
  const organization = useOrganization()
  const tenantKey = useTenantKey()
  const actorId = tenantKey[1]
  const tenantRequest = useTenantRequests()
  const client = useQueryClient()
  const navigate = useNavigate()
  const permissions = useQuery({
    queryKey: [...tenantKey, 'effective-permissions'],
    queryFn: async ({ signal }) => {
      const result = await getEffectivePermissions(signal)
      if (result.organization.id !== organizationId) throw new Error('Organization selection changed. Reload your organizations.')
      return result
    }, refetchOnWindowFocus: true, staleTime: 0,
  })
  const [offset, setOffset] = useState(0)
  const [datasetFilter, setDatasetFilter] = useState<ImportDataset | ''>('')
  const [statusFilter, setStatusFilter] = useState<ImportRunStatus | ''>('')
  const [sourceFilter, setSourceFilter] = useState('')
  const [storeFilter, setStoreFilter] = useState('')
  const [sourceOffset, setSourceOffset] = useState(0)
  const [storeOffset, setStoreOffset] = useState(0)
  const [recoveryIntent, setRecoveryIntent] = useState(() => readImportUploadIntent(actorId, organizationId))
  const [dataset, setDataset] = useState<ImportDataset>(recoveryIntent?.dataset ?? 'PRODUCTS')
  const [storeId, setStoreId] = useState(recoveryIntent?.storeId ?? '')
  const [sourceId, setSourceId] = useState(recoveryIntent?.sourceId ?? '')
  const [delimiter, setDelimiter] = useState<'COMMA' | 'SEMICOLON'>(recoveryIntent?.delimiter ?? 'COMMA')
  const [file, setFile] = useState<File | null>(null)
  const [sourceKey, setSourceKey] = useState('')
  const [sourceName, setSourceName] = useState('')
  const [sourceKind, setSourceKind] = useState<(typeof sourceKinds)[number]>('SPREADSHEET')
  const [showSourceForm, setShowSourceForm] = useState(false)

  const canManageImports = permissions.data?.organizationActions.includes('MANAGE_DATA_IMPORTS') ?? false
  const canUpload = isStoreScoped(dataset)
    ? Boolean(permissions.data && (permissions.data.allStoreActions.includes('PREPARE_DATA_IMPORT')
      || permissions.data.storeGrants.some(grant => grant.storeId === storeId && grant.actions.includes('PREPARE_DATA_IMPORT'))))
    : canManageImports
  const sources = useQuery({
    queryKey: [...tenantKey, 'data-import-sources', sourceOffset],
    queryFn: ({ signal }) => listImportSources(organizationId, sourceOffset, signal, 100),
    refetchOnWindowFocus: true,
  })
  const stores = useQuery({
    queryKey: [...tenantKey, 'active-import-stores', storeOffset],
    queryFn: ({ signal }) => listStores(organizationId, 'ACTIVE', '', storeOffset, signal, 25),
    refetchOnWindowFocus: true,
  })
  const template = useQuery({
    queryKey: [...tenantKey, 'data-import-template', dataset],
    queryFn: ({ signal }) => getImportTemplate(organizationId, dataset, signal),
  })
  const query = {
    offset, limit: 25,
    ...(datasetFilter ? { dataset: datasetFilter } : {}),
    ...(statusFilter ? { status: statusFilter } : {}),
    ...(sourceFilter ? { sourceId: sourceFilter } : {}),
    ...(storeFilter ? { storeId: storeFilter } : {}),
  }
  const runs = useQuery({
    queryKey: [...tenantKey, 'data-import-runs', query],
    queryFn: ({ signal }) => listImportRuns(organizationId, query, signal),
    refetchOnWindowFocus: true, refetchInterval: 30000,
  })
  const visibleSources = (sources.data?.items ?? []).filter(source => isImportSourceInScope(source.storeId, dataset, storeId))
  const savedSourceUnavailable = Boolean(recoveryIntent && sourceId === recoveryIntent.sourceId
    && !visibleSources.some(source => source.id === recoveryIntent.sourceId))
  const savedStoreUnavailable = Boolean(recoveryIntent?.storeId && storeId === recoveryIntent.storeId
    && !(stores.data?.items ?? []).some(store => store.id === recoveryIntent.storeId))
  const selectedDataset = importDatasets.find(item => item.value === dataset)!

  const register = useMutation({
    mutationFn: (scopeStoreId: string | undefined) => registerImportSource(organizationId, {
      sourceKey: sourceKey.trim(), displayName: sourceName.trim(), kind: sourceKind,
      ...(scopeStoreId ? { storeId: scopeStoreId } : {}),
    }, tenantRequest()),
    onSuccess: (created: DataImportSource) => {
      setSourceId(created.id ?? '')
      setSourceKey('')
      setSourceName('')
      setShowSourceForm(false)
      void client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-sources'] })
    },
  })
  const uploadLock = useRef(false)
  const upload = useMutation({
    retry: false,
    mutationFn: async (submission: UploadSubmission) => {
      if (submission.file.size > submission.maximumUploadBytes) throw new Error('The selected file exceeds the server upload limit shown above.')
      if (isStoreScoped(submission.dataset) && !submission.storeId) throw new Error('Choose an authorized active store.')
      const prepared = await prepareImportUpload(submission.file, {
        actorId: submission.actorId,
        organizationId: submission.organizationId,
        sourceId: submission.sourceId,
        dataset: submission.dataset,
        storeId: submission.storeId,
        delimiter: submission.delimiter,
        filename: submission.file.name,
      })
      const savedIntent = readImportUploadIntent(submission.actorId, submission.organizationId)
      let intent = savedIntent
      if (intent) {
        if (!matchesImportUploadIntent(intent, prepared)) {
          setRecoveryIntent(intent)
          throw new UploadIntentMismatchError()
        }
      } else {
        intent = newImportUploadIntent(prepared)
      }
      saveImportUploadIntent(intent)
      setRecoveryIntent(intent)
      const result = await uploadImportCsv(submission.organizationId, {
        requestId: intent.requestId,
        sourceId: prepared.sourceId,
        dataset: prepared.dataset,
        ...(prepared.storeId ? { storeId: prepared.storeId } : {}),
        filename: prepared.filename,
        delimiter: prepared.delimiter,
        content: prepared.content,
      }, submission.signal)
      if (!result.run?.runId) throw new UploadOutcomeUnknownError()
      return {
        result,
        requestId: intent.requestId,
        actorId: submission.actorId,
        organizationId: submission.organizationId,
      }
    },
    onSuccess: async ({ result, requestId, actorId: submittedActorId, organizationId: submittedOrganizationId }) => {
      const runId = result.run?.runId
      if (runId) {
        clearImportUploadIntent(submittedActorId, submittedOrganizationId, requestId)
        setRecoveryIntent(null)
        await client.invalidateQueries({ queryKey: [...tenantKey, 'data-import-runs'] })
        await navigate({ to: '/organizations/$organizationId/data-imports/runs/$runId', params: { organizationId: submittedOrganizationId, runId } })
      }
    },
  })

  function submitUpload(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (uploadLock.current || upload.isPending || !file || !sourceId || !template.data) return
    uploadLock.current = true
    const submission: UploadSubmission = Object.freeze({
      actorId,
      organizationId,
      sourceId,
      dataset,
      storeId: storeId || null,
      delimiter,
      file,
      maximumUploadBytes: template.data.maximumUploadBytes ?? 0,
      signal: tenantRequest(),
    })
    void upload.mutateAsync(submission).catch(() => undefined).finally(() => { uploadLock.current = false })
  }

  function startNewUpload() {
    if (upload.isPending) return
    clearImportUploadIntent(actorId, organizationId, recoveryIntent?.requestId)
    setRecoveryIntent(null)
    upload.reset()
  }

  function changeDataset(next: ImportDataset) {
    setDataset(next)
    setStoreId('')
    setSourceId('')
    setFile(null)
  }

  function changeFilter<T>(setter: (value: T) => void, value: T) {
    setter(value)
    setOffset(0)
  }

  if (permissions.isError && !permissions.data) return <div className="space-y-4"><StateMessage state="unavailable" title="Import access unavailable" description={errorMessage(permissions.error)} /><Button variant="outline" onClick={() => { void permissions.refetch() }}>Check access again</Button></div>

  return <div className="space-y-10">
    <header className="space-y-3">
      <p className="text-xs font-semibold uppercase tracking-[0.18em] text-primary">Operations workspace</p>
      <h2 className="text-3xl font-semibold tracking-tight">Data imports</h2>
      <p className="max-w-3xl leading-relaxed text-muted-foreground">Bring approved source files into the catalog, stores and operational history. Every run keeps its source, mapping, validation and activation outcome for review and recovery.</p>
    </header>

    <section aria-labelledby="new-import-heading" className="space-y-6 rounded-2xl border border-border bg-card p-5 sm:p-7">
      <div><h3 id="new-import-heading" className="text-xl font-semibold">Start an import</h3><p className="mt-2 text-sm text-muted-foreground">The server saves the file and its structural scan before column mapping begins.</p></div>
      <div className="grid gap-5 sm:grid-cols-2">
        <label className="text-sm font-medium">Import type<select value={dataset} onChange={event => { changeDataset(event.target.value as ImportDataset) }} disabled={upload.isPending} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base">{importDatasets.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}</select><span className="mt-2 block font-normal text-muted-foreground">{selectedDataset.description}</span></label>
        {isStoreScoped(dataset) && <div className="space-y-2"><label htmlFor="import-store" className="text-sm font-medium">Authorized active store</label><select id="import-store" value={storeId} disabled={upload.isPending} onChange={event => { setStoreId(event.target.value); setSourceId('') }} className="block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base"><option value="">Choose a store</option>{(stores.data?.items ?? []).map(store => <option key={store.id} value={store.id}>{store.name} · {store.code}</option>)}{savedStoreUnavailable && <option value={recoveryIntent!.storeId!}>Saved store (server access will be checked)</option>}</select>{stores.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(stores.error)}</p>}{storeOffset > 0 && <Button type="button" variant="link" className="px-0" disabled={upload.isPending} onClick={() => { setStoreOffset(Math.max(0, storeOffset - 25)) }}>Previous stores</Button>}{stores.data?.hasMore && <Button type="button" variant="link" className="px-0" disabled={upload.isPending} onClick={() => { setStoreOffset(storeOffset + 25) }}>Load more authorized stores</Button>}</div>}
        <label className="text-sm font-medium">Import source<select value={sourceId} onChange={event => { setSourceId(event.target.value) }} disabled={upload.isPending || (isStoreScoped(dataset) && !storeId)} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base"><option value="">Choose a registered source</option>{visibleSources.map(source => <option key={source.id} value={source.id}>{source.displayName} · {source.kind}</option>)}{savedSourceUnavailable && <option value={recoveryIntent!.sourceId}>Saved source (server access will be checked)</option>}</select><span className="mt-2 block font-normal text-muted-foreground">Sources are bound to their organization or assigned store.</span></label>
      </div>
      {sources.isError && <p role="alert" className="text-sm text-destructive">Import sources could not be loaded. {errorMessage(sources.error)}</p>}
      {visibleSources.length === 0 && !sources.isPending && <div className="rounded-xl border border-dashed border-border p-4"><p className="text-sm">No registered source is available for this scope.</p>{canManageImports && (!isStoreScoped(dataset) || storeId) ? <Button type="button" variant="outline" className="mt-3" onClick={() => { setShowSourceForm(value => !value) }}>{showSourceForm ? 'Close source form' : 'Register an import source'}</Button> : <p className="mt-2 text-sm text-muted-foreground">{isStoreScoped(dataset) && !storeId ? 'Choose an authorized active store to see or register a store-scoped source.' : 'Ask an Org Admin to register the source for this organization or store.'}</p>}</div>}
      {(sourceOffset > 0 || sources.data?.hasMore) && <nav aria-label="Import source pages" className="flex flex-wrap gap-3"><Button type="button" variant="outline" disabled={sourceOffset === 0 || sources.isFetching} onClick={() => { setSourceOffset(Math.max(0, sourceOffset - 100)) }}>Previous sources</Button><Button type="button" variant="outline" disabled={!sources.data?.hasMore || sources.isFetching} onClick={() => { setSourceOffset(sourceOffset + 100) }}>Next sources</Button></nav>}
      {showSourceForm && canManageImports && <form className="grid gap-4 rounded-xl border border-border p-4 sm:grid-cols-2" onSubmit={event => { event.preventDefault(); register.mutate(isStoreScoped(dataset) ? storeId : undefined) }}>
        <label className="text-sm font-medium">Source key<input required maxLength={128} value={sourceKey} onChange={event => { setSourceKey(event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base" /></label>
        <label className="text-sm font-medium">Display name<input required maxLength={160} value={sourceName} onChange={event => { setSourceName(event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base" /></label>
        <label className="text-sm font-medium">Source kind<select value={sourceKind} onChange={event => { setSourceKind(event.target.value as (typeof sourceKinds)[number]) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base">{sourceKinds.map(kind => <option key={kind}>{kind}</option>)}</select></label>
        <div className="flex items-end gap-3"><Button type="submit" disabled={register.isPending || !sourceKey.trim() || !sourceName.trim()}>{register.isPending ? 'Registering source…' : 'Register source'}</Button><Button type="button" variant="outline" onClick={() => { setShowSourceForm(false) }}>Cancel</Button></div>
        {register.isError && <p role="alert" className="sm:col-span-2 text-sm text-destructive">{errorMessage(register.error)}</p>}
      </form>}
      {register.isSuccess && <p role="status">Import source registered.</p>}

      <div className="space-y-4 border-t border-border pt-6">
        <div><h4 className="font-semibold">Versioned CSV template</h4><p className="mt-1 text-sm text-muted-foreground">{template.isPending ? 'Loading the server schema…' : template.isError ? errorMessage(template.error) : `Schema v${template.data.schemaVersion} · maximum ${formatBytes(template.data.maximumUploadBytes)} · ${template.data.maximumDatasetRecordCount?.toLocaleString()} rows for upload, staging and atomic activation · ${template.data.maximumColumnCount} columns · UTF-8 CSV`}</p>{dataset === 'OPENING_STOCK' && template.data && <p className="mt-2 text-sm text-muted-foreground">Include every position in the physical count. One store opening cannot be split across separately activated files.</p>}{dataset !== 'OPENING_STOCK' && template.data && <p className="mt-2 text-sm text-muted-foreground">Larger ordinary imports may use separate files. Validate, preview and confirm each file independently.</p>}</div>
        {template.data && <div className="space-y-4 rounded-xl bg-muted/40 p-4">
          <div className="flex flex-wrap items-center justify-between gap-3"><p className="text-sm">Header-only template generated from the current server contract.</p><Button type="button" variant="outline" onClick={() => downloadCsvTemplate(template.data!)}>Download CSV template</Button></div>
          <ul className="grid gap-2 sm:grid-cols-2">{template.data.fields?.map(field => <li key={field.key} className="min-w-0 rounded-lg border border-border bg-background p-3"><p className="break-all font-mono text-sm">{field.key}{field.required ? ' · required' : ' · optional'}</p><p className="mt-1 text-xs text-muted-foreground">{field.kind ? `${field.kind}: ${formatImportKind(field.kind)}` : 'Canonical field'}</p></li>)}</ul>
        </div>}
      </div>

      {recoveryIntent && !upload.isPending && canUpload && <div role="region" aria-label="Saved upload recovery" className="space-y-3 rounded-xl border border-border p-4"><h4 className="font-semibold">{uploadRecoveryTitle(upload.error)}</h4><p className="text-sm text-muted-foreground">{uploadRecoveryDescription(upload.error)}</p><Button type="button" variant="outline" onClick={startNewUpload}>Discard saved request and start a new upload</Button></div>}
      {canUpload ? <form className="grid gap-5 border-t border-border pt-6 sm:grid-cols-2" onSubmit={submitUpload}>
        <div className="space-y-2">
          <CsvFileDropzone file={file} onFile={setFile} disabled={upload.isPending} />
          <p className="text-sm text-muted-foreground">Raw file contents are sent to the server and are not stored in browser storage.</p>
          {file && template.data && <p className="text-sm" role="status">{file.name} · {formatBytes(file.size)}{file.size > (template.data.maximumUploadBytes ?? 0) ? ' · exceeds the server limit' : ''}</p>}
        </div>
        <label className="text-sm font-medium">CSV delimiter<select value={delimiter} disabled={upload.isPending} onChange={event => { setDelimiter(event.target.value as 'COMMA' | 'SEMICOLON') }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-4 py-2.5 text-base"><option value="COMMA">Comma (,)</option><option value="SEMICOLON">Semicolon (;)</option></select><span className="mt-2 block font-normal text-muted-foreground">Encoding must be UTF-8. The server checks structure and row limits.</span></label>
        <div className="flex flex-wrap items-center gap-3 sm:col-span-2"><Button type="submit" disabled={upload.isPending || !template.data || !sourceId || !file || file.size > (template.data?.maximumUploadBytes ?? 0) || (isStoreScoped(dataset) && !storeId)}>{upload.isPending ? 'Uploading and scanning…' : recoveryIntent ? 'Check or resume saved upload' : 'Upload and inspect'}</Button>{upload.isPending && <p role="status" className="text-sm text-muted-foreground">Waiting for the server to save the file and finish its structural scan. No estimated percentage is shown.</p>}</div>
        {upload.isError && <p role="alert" className="sm:col-span-2 text-sm text-destructive">{displayError(upload.error)}{recoveryIntent && isUploadOutcomeUncertain(upload.error) && ' The saved request is kept for an explicit exact retry.'}</p>}
      </form> : <p role="status" className="border-t border-border pt-6 text-sm text-muted-foreground">This account can review imports but cannot upload data for the selected scope. Ask an authorized store operator or Org Admin to continue.</p>}
    </section>

    <section aria-labelledby="runs-heading" className="space-y-6">
      <div><h3 id="runs-heading" className="text-2xl font-semibold">Import runs</h3><p className="mt-2 text-sm text-muted-foreground">Results are server paginated and limited to the organization or stores you can currently read.</p></div>
      <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <label className="text-sm font-medium">Type<select value={datasetFilter} onChange={event => { changeFilter(setDatasetFilter, event.target.value as ImportDataset | '') }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2"><option value="">All types</option>{importDatasets.map(item => <option key={item.value} value={item.value}>{item.label}</option>)}</select></label>
        <label className="text-sm font-medium">Status<select value={statusFilter} onChange={event => { changeFilter(setStatusFilter, event.target.value as ImportRunStatus | '') }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2"><option value="">All statuses</option>{['UPLOADED', 'SCANNED', 'MAPPED', 'VALIDATING', 'VALIDATED', 'VALIDATED_WITH_WARNINGS', 'PREVIEWED', 'READY_TO_COMMIT', 'COMMITTING', 'COMMITTED', 'RECONCILED', 'DUPLICATE', 'REJECTED', 'FAILED_RECOVERABLE', 'FAILED_TERMINAL', 'ABORTED'].map(value => <option key={value}>{value}</option>)}</select></label>
        <label className="text-sm font-medium">Source<select value={sourceFilter} onChange={event => { changeFilter(setSourceFilter, event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2"><option value="">All visible sources</option>{(sources.data?.items ?? []).map(source => <option key={source.id} value={source.id}>{source.displayName}</option>)}</select></label>
        <div><label htmlFor="run-store-filter" className="text-sm font-medium">Authorized store</label><select id="run-store-filter" value={storeFilter} onChange={event => { changeFilter(setStoreFilter, event.target.value) }} className="mt-2 block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2"><option value="">All visible stores</option>{(stores.data?.items ?? []).map(store => <option key={store.id} value={store.id}>{store.name}</option>)}</select>{((storeOffset > 0) || stores.data?.hasMore) && <nav aria-label="Import store filter pages" className="mt-2 flex flex-wrap gap-2"><Button type="button" variant="link" className="px-0" disabled={storeOffset === 0 || stores.isFetching} onClick={() => { setStoreOffset(Math.max(0, storeOffset - 25)) }}>Previous filter stores</Button><Button type="button" variant="link" className="px-0" disabled={!stores.data?.hasMore || stores.isFetching} onClick={() => { setStoreOffset(storeOffset + 25) }}>Next filter stores</Button></nav>}</div>
      </div>
      {(datasetFilter || statusFilter || sourceFilter || storeFilter) && <div className="flex justify-end"><Button type="button" variant="outline" disabled={runs.isFetching} onClick={() => { setDatasetFilter(''); setStatusFilter(''); setSourceFilter(''); setStoreFilter(''); setOffset(0) }}>Clear filters</Button></div>}
      {runs.isPending ? <StateMessage state="loading" title="Loading import runs" description="Checking the current server page and filters." />
        : runs.isError ? <div className="space-y-4"><StateMessage state="unavailable" title="Import runs unavailable" description={errorMessage(runs.error)} /><Button variant="outline" onClick={() => { void runs.refetch() }}>Check again</Button></div>
          : runs.data.items?.length === 0 ? <StateMessage state="empty" title="No imports in this view" description="Choose a different filter or start an import above. The list does not include runs outside your current access." />
            : <ul className="space-y-3">{runs.data.items?.map(run => <li key={run.runId} className="rounded-2xl border border-border bg-card p-5"><div className="flex flex-wrap items-start justify-between gap-4"><div className="min-w-0"><AppLink href={`/organizations/${organizationId}/data-imports/runs/${run.runId}`} className="break-all text-lg font-semibold text-primary underline">{datasetName(run.dataset)} · {run.fileName ?? 'CSV import'}</AppLink><p className="mt-2 text-sm text-muted-foreground">{run.sourceName ?? 'Source unavailable'}{run.storeName ? ` · ${run.storeName}` : ' · organization scope'}</p></div><span className="rounded-full border border-border px-3 py-1 text-sm font-medium">{run.status ?? 'Unknown status'}</span></div><p className="mt-4 text-sm">{run.sourceRecordCount ?? '—'} rows · {run.blockingCount ?? 0} blocking issues · {run.warningCount ?? 0} warnings · updated {formatDate(run.updatedAt)}</p></li>)}</ul>}
      {runs.data && ((offset > 0) || runs.data.hasMore) && <nav aria-label="Import run pages" className="flex flex-wrap gap-3"><Button type="button" variant="outline" disabled={offset === 0 || runs.isFetching} onClick={() => { setOffset(Math.max(0, offset - 25)) }}>Previous runs</Button><Button type="button" variant="outline" disabled={!runs.data.hasMore || runs.isFetching} onClick={() => { setOffset(offset + 25) }}>Next runs</Button></nav>}
    </section>
    <p className="text-sm text-muted-foreground">Current organization: {organization.name}. <AppLink href={`/organizations/${organizationId}/settings`} className="text-primary underline">Review organization settings</AppLink></p>
  </div>
}

function datasetName(dataset?: ImportDataset) {
  return importDatasets.find(item => item.value === dataset)?.label ?? 'Import'
}

function formatBytes(bytes?: number) {
  if (!Number.isFinite(bytes) || !bytes) return 'unknown size'
  return bytes >= 1024 * 1024 ? `${(bytes / 1024 / 1024).toFixed(0)} MiB` : `${Math.ceil(bytes / 1024)} KiB`
}

function formatDate(value?: string) {
  if (!value) return 'unknown time'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? 'unknown time' : new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' }).format(date)
}

function displayError(error: unknown) {
  if (error instanceof ApiError) return errorMessage(error)
  return error instanceof Error ? error.message : errorMessage(error)
}

function uploadRecoveryTitle(error: unknown) {
  if (error instanceof UploadIntentMismatchError) return 'Selected file does not match the saved upload'
  if (error instanceof UploadFileEncodingError) return 'Selected file cannot be read'
  if (isUploadOutcomeUncertain(error)) return 'Upload response needs confirmation'
  if (error instanceof ApiError && error.code === 'IDEMPOTENCY_CONFLICT') return 'Saved upload request conflicts'
  if (error instanceof ApiError) return 'Saved upload request was rejected'
  return 'Upload response needs confirmation'
}

function uploadRecoveryDescription(error: unknown) {
  if (error instanceof UploadIntentMismatchError) return 'No request was sent. Select the original file and settings, or explicitly discard this request before starting another upload.'
  if (error instanceof UploadFileEncodingError) return 'No upload request was sent. Choose a valid UTF-8 CSV, or explicitly discard this saved request before starting another upload.'
  if (isUploadOutcomeUncertain(error)) return 'The server may have saved this upload even though its response could not confirm the outcome. Select the same CSV and keep the saved source, type, store and delimiter. The browser checks the exact file and request details before reusing the original request ID. File contents and filename are not saved.'
  if (error instanceof ApiError) return 'The server returned a response, but this upload was not confirmed as successful. Review the error above, then retry the exact saved request or explicitly start a new one.'
  return 'The server may have saved this upload even though its response was lost. Select the same CSV and keep the saved source, type, store and delimiter. The browser checks the exact file and request details before reusing the original request ID. File contents and filename are not saved.'
}

function isUploadOutcomeUncertain(error: unknown) {
  if (error instanceof UploadIntentMismatchError || error instanceof UploadFileEncodingError) return false
  return !(error instanceof ApiError) || error.status < 400 || error.status >= 500
}

function downloadCsvTemplate(data: DataImportTemplate) {
  if (!data.csvHeader) return
  const blob = new Blob([`${data.csvHeader}\r\n`], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `stockrescue-${(data.dataset ?? 'import').toLowerCase()}-v${data.schemaVersion ?? 1}.csv`
  link.click()
  URL.revokeObjectURL(url)
}
