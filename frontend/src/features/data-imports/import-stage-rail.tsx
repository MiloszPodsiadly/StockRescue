import type { DataImportRunView } from '@/api/data-imports'

type ImportAction = NonNullable<DataImportRunView['allowedActions']>[number]
type StageTone = 'complete' | 'active' | 'restricted' | 'attention' | 'waiting' | 'not-required'
type ImportStage = { title: string, state: string, detail: string, tone: StageTone }

const previewStatuses = new Set<DataImportRunView['status']>([
  'PREVIEWED', 'READY_TO_COMMIT', 'COMMITTING', 'COMMITTED', 'RECONCILED',
])

function deriveImportStages(run: DataImportRunView): ImportStage[] {
  const status = run.status
  const allows = (action: ImportAction) => run.allowedActions?.includes(action) ?? false
  const mappingRevision = run.mappingRevision ?? 0
  const validationRevision = run.validationRevision ?? 0
  const previewSaved = Boolean(run.previewManifestId && run.previewSha256 && previewStatuses.has(status))
  const openingStock = run.dataset === 'OPENING_STOCK'
  const validationCounts = [
    typeof run.blockingCount === 'number' ? `${run.blockingCount} blocking issues` : null,
    typeof run.warningCount === 'number' ? `${run.warningCount} warnings` : null,
  ].filter((count): count is string => count !== null)

  const upload: ImportStage = status === 'UPLOADED'
    ? { title: 'Upload and scan', state: 'Scan pending', detail: 'The server saved the run and is checking its CSV structure.', tone: 'active' }
    : status
      ? { title: 'Upload and scan', state: 'Run saved', detail: `The server reports ${status}.`, tone: 'complete' }
      : { title: 'Upload and scan', state: 'Status unavailable', detail: 'The server has not supplied a run status.', tone: 'waiting' }

  const mapping: ImportStage = mappingRevision > 0
    ? allows('READ_MAPPING')
      ? { title: 'Column mapping', state: `Revision r${mappingRevision} saved`, detail: 'The current mapping revision is available for review.', tone: 'complete' }
      : { title: 'Column mapping', state: 'Saved · access restricted', detail: 'A mapping exists, but current access does not allow reading it.', tone: 'restricted' }
    : status === 'SCANNED' && allows('EDIT_MAPPING')
      ? { title: 'Column mapping', state: 'Ready to map', detail: 'Review every source column and save the mapping on the server.', tone: 'active' }
      : status === 'SCANNED'
        ? { title: 'Column mapping', state: 'Mapping access required', detail: 'Current permissions do not allow saving a mapping.', tone: 'restricted' }
        : { title: 'Column mapping', state: 'Waiting for scan', detail: 'A mapping can be reviewed after the server scans the file.', tone: 'waiting' }

  const validation: ImportStage = validationRevision > 0
    ? allows('READ_ISSUES')
      ? { title: 'Validation', state: `Revision r${validationRevision} available`, detail: validationCounts.length ? `${validationCounts.join(' · ')} from the server.` : 'The run response does not include issue totals.', tone: 'complete' }
      : { title: 'Validation', state: 'Results · access restricted', detail: 'A validation revision exists, but current access does not allow reading its issues.', tone: 'restricted' }
    : mappingRevision > 0 && allows('VALIDATE')
      ? { title: 'Validation', state: 'Ready to validate', detail: 'The authorized operator can validate the saved mapping.', tone: 'active' }
      : mappingRevision > 0
        ? { title: 'Validation', state: 'Validation access required', detail: 'Current permissions do not allow starting validation.', tone: 'restricted' }
        : { title: 'Validation', state: 'Waiting for mapping', detail: 'Validation uses the saved server mapping revision.', tone: 'waiting' }

  const preview: ImportStage = previewSaved
    ? allows('READ_PREVIEW')
      ? { title: 'Preview', state: 'Manifest and digest saved', detail: 'The run view includes a server manifest and digest for its saved preview.', tone: 'complete' }
      : { title: 'Preview', state: 'Saved · access restricted', detail: 'A preview exists, but current access does not allow reading it.', tone: 'restricted' }
    : validationRevision > 0 && allows('CREATE_PREVIEW')
      ? { title: 'Preview', state: 'Ready to create', detail: 'The authorized operator can request a preview from the current validation.', tone: 'active' }
      : validationRevision > 0
        ? { title: 'Preview', state: 'Preview access required', detail: 'Current permissions do not allow creating a preview.', tone: 'restricted' }
        : { title: 'Preview', state: 'Waiting for validation', detail: 'A preview is created from a saved validation revision.', tone: 'waiting' }

  const confirmedStatuses = new Set<DataImportRunView['status']>(['READY_TO_COMMIT', 'COMMITTING', 'COMMITTED', 'RECONCILED'])
  const confirmation: ImportStage = confirmedStatuses.has(status)
    ? { title: 'Confirmation', state: 'Recorded by server', detail: 'The run has advanced beyond preview confirmation.', tone: 'complete' }
    : run.previewConfirmed
      ? { title: 'Confirmation', state: 'Preview confirmation recorded', detail: 'The exact preview has been confirmed on the server.', tone: 'complete' }
      : status === 'PREVIEWED' && allows('CONFIRM_PREVIEW')
        ? { title: 'Confirmation', state: 'Exact preview awaits review', detail: 'Review the current preview and any warnings before confirming it.', tone: 'active' }
        : status === 'PREVIEWED'
          ? { title: 'Confirmation', state: 'Confirmation access required', detail: 'Current permissions do not allow confirming this preview.', tone: 'restricted' }
          : { title: 'Confirmation', state: 'Waiting for preview', detail: 'Confirmation is tied to the exact server preview.', tone: 'waiting' }

  const approval: ImportStage = !openingStock
    ? { title: 'Independent count approval', state: 'Not required', detail: 'This import does not initialize opening stock.', tone: 'not-required' }
    : run.countManifestId && run.approvalId
      ? { title: 'Independent count approval', state: 'Approval recorded', detail: 'The server links approval to the current count manifest.', tone: 'complete' }
      : run.previewConfirmed && allows('APPROVE_CUTOVER')
        ? { title: 'Independent count approval', state: 'Approval permission present', detail: 'The server still checks that this operator is independent for the exact count.', tone: 'active' }
        : run.previewConfirmed
          ? { title: 'Independent count approval', state: 'Different approver required', detail: 'A different currently authorized operator must approve this exact count.', tone: 'restricted' }
          : run.countManifestId && allows('APPROVE_CUTOVER')
            ? { title: 'Independent count approval', state: 'Awaiting preview confirmation', detail: 'Approval follows confirmation of the exact count preview.', tone: 'waiting' }
            : { title: 'Independent count approval', state: 'Waiting for exact count', detail: 'Opening stock needs a complete count and independent approval.', tone: 'waiting' }

  const activation: ImportStage = status === 'COMMITTING'
    ? { title: 'Activation', state: 'Server operation in progress', detail: 'Check the durable run status before any recovery action.', tone: 'active' }
    : status === 'COMMITTED' || status === 'RECONCILED'
      ? { title: 'Activation', state: 'Business activation recorded', detail: 'The server reports the committed business result.', tone: 'complete' }
      : status === 'READY_TO_COMMIT' && allows('ACTIVATE') && previewSaved && allows('READ_PREVIEW')
        ? { title: 'Activation', state: 'Activation permission present', detail: 'The exact preview, version binding, count approval when required and explicit confirmation are still checked before submission.', tone: 'active' }
        : status === 'READY_TO_COMMIT' && allows('ACTIVATE')
          ? { title: 'Activation', state: 'Exact preview review required', detail: 'The activation action is authorized, but the saved preview must be available for exact review first.', tone: 'waiting' }
        : status === 'READY_TO_COMMIT'
          ? { title: 'Activation', state: 'Activation access required', detail: 'Current permissions do not allow activating this run.', tone: 'restricted' }
          : status === 'FAILED_RECOVERABLE'
            ? { title: 'Activation', state: 'Recovery required', detail: `Server recovery target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
            : status === 'DUPLICATE'
              ? { title: 'Activation', state: 'Duplicate · no new activation', detail: 'Review the original run for its saved business outcome.', tone: 'attention' }
              : { title: 'Activation', state: 'Waiting for confirmation', detail: 'Activation availability comes from the current server state and permissions.', tone: 'waiting' }

  const outcome: ImportStage = status === 'RECONCILED'
    ? { title: 'Reconciliation and outcome', state: 'Reconciled by server', detail: 'The opening count has a saved reconciliation outcome.', tone: 'complete' }
    : status === 'COMMITTED'
      ? { title: 'Reconciliation and outcome', state: openingStock ? 'Business data committed' : 'Business outcome committed', detail: openingStock ? 'The run does not yet report a reconciliation status.' : 'Event delivery is tracked separately from business activation.', tone: openingStock ? 'active' : 'complete' }
      : status === 'DUPLICATE'
        ? { title: 'Reconciliation and outcome', state: 'Original outcome required', detail: 'This run did not create a new activation.', tone: 'attention' }
        : status === 'FAILED_RECOVERABLE'
          ? { title: 'Reconciliation and outcome', state: 'Recoverable state', detail: `Use the server target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
          : status === 'FAILED_TERMINAL' || status === 'REJECTED' || status === 'ABORTED'
            ? { title: 'Reconciliation and outcome', state: `Run ended · ${status}`, detail: 'No committed outcome is reported for this run.', tone: 'attention' }
            : { title: 'Reconciliation and outcome', state: 'Waiting for server outcome', detail: 'The durable outcome appears here after activation.', tone: 'waiting' }

  return [upload, mapping, validation, preview, confirmation, approval, activation, outcome]
}

const toneClasses: Record<StageTone, string> = {
  complete: 'border-emerald-600/30 bg-emerald-500/5',
  active: 'border-primary/40 bg-primary/5',
  restricted: 'border-amber-600/30 bg-amber-500/5',
  attention: 'border-destructive/30 bg-destructive/5',
  waiting: 'border-border bg-muted/20',
  'not-required': 'border-border bg-background',
}

export function ImportStageRail({ run }: { run: DataImportRunView }) {
  const stages = deriveImportStages(run)
  return <section aria-labelledby="import-stage-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6">
    <div>
      <h3 id="import-stage-heading" className="text-xl font-semibold">Run checkpoints</h3>
      <p className="mt-2 text-sm text-muted-foreground">This overview reflects saved server status and current permissions. It does not advance or confirm any step.</p>
    </div>
    <ol className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">
      {stages.map(stage => <li key={stage.title} className={`min-w-0 rounded-xl border p-4 ${toneClasses[stage.tone]}`}>
        <h4 className="text-sm font-semibold">{stage.title}</h4>
        <p className="mt-2 text-sm font-medium">{stage.state}</p>
        <p className="mt-1 text-xs leading-relaxed text-muted-foreground">{stage.detail}</p>
      </li>)}
    </ol>
  </section>
}
