import type { DataImportRunView } from '@/api/data-imports'

type ImportAction = NonNullable<DataImportRunView['allowedActions']>[number]
type ImportStatus = NonNullable<DataImportRunView['status']>
type StageTone = 'complete' | 'active' | 'attention' | 'waiting' | 'not-required'
type ImportStage = { title: string, state: string, detail: string, tone: StageTone }

const completedValidationStatuses = new Set<ImportStatus>([
  'VALIDATED', 'VALIDATED_WITH_WARNINGS', 'PREVIEWED', 'READY_TO_COMMIT', 'COMMITTING',
  'COMMITTED', 'RECONCILED', 'DUPLICATE',
])
const completedValidationRetryTargets = new Set<ImportStatus>([
  'VALIDATED', 'VALIDATED_WITH_WARNINGS', 'PREVIEWED', 'READY_TO_COMMIT', 'COMMITTING',
])
const downstreamStatuses = new Set<ImportStatus>(['READY_TO_COMMIT', 'COMMITTING', 'COMMITTED', 'RECONCILED'])

const actionUnavailableDetail = 'The current run view does not report this step as available.'

function hasAction(run: DataImportRunView, action: ImportAction) {
  return run.allowedActions?.includes(action) === true
}

function hasCompletedValidation(run: DataImportRunView, status: ImportStatus | undefined,
  mappingRevision: number, validationRevision: number) {
  if (!status || mappingRevision < 1 || validationRevision < 1) return false
  if (completedValidationStatuses.has(status)) return true
  if (status === 'FAILED_RECOVERABLE') {
    return run.retryStatus !== undefined && completedValidationRetryTargets.has(run.retryStatus)
  }
  if (status === 'FAILED_TERMINAL' || status === 'ABORTED') {
    return Boolean(run.previewSha256) || hasAction(run, 'READ_ISSUES')
  }
  return false
}

function issueTotals(run: DataImportRunView) {
  const totals = [
    typeof run.blockingCount === 'number' ? `${run.blockingCount} blocking issues` : null,
    typeof run.warningCount === 'number' ? `${run.warningCount} warnings` : null,
  ].filter((value): value is string => value !== null)
  if (totals.length === 2) return `${totals[0]} · ${totals[1]} from the server.`
  if (totals.length === 1) {
    const missing = typeof run.blockingCount === 'number' ? 'warning total' : 'blocking total'
    return `${totals[0]}; ${missing} not included in this response.`
  }
  return 'Issue totals are not included in this response.'
}

function endedWithoutNextStep(status: ImportStatus | undefined) {
  return status === 'DUPLICATE' || status === 'REJECTED' || status === 'FAILED_TERMINAL' || status === 'ABORTED'
}

function deriveImportStages(run: DataImportRunView): ImportStage[] {
  const status = run.status
  const mappingRevision = run.mappingRevision ?? 0
  const validationRevision = run.validationRevision ?? 0
  const openingStock = run.dataset === 'OPENING_STOCK'
  const hasPreviewProof = Boolean(run.previewManifestId && run.previewSha256)
  const canReadPreview = hasAction(run, 'READ_PREVIEW')
  const previewPayloadAvailable = hasPreviewProof && canReadPreview
  const validationComplete = hasCompletedValidation(run, status, mappingRevision, validationRevision)

  const upload: ImportStage = !status
    ? { title: 'Upload and scan', state: 'Status unavailable', detail: 'The current response does not include server run status.', tone: 'waiting' }
    : status === 'UPLOADED'
      ? { title: 'Upload and scan', state: 'Scan pending', detail: 'The server saved the run and is checking its CSV structure.', tone: 'active' }
      : { title: 'Upload and scan', state: 'Run saved', detail: `Server status: ${status}.`, tone: 'complete' }

  let mapping: ImportStage
  if (mappingRevision > 0) {
    mapping = {
      title: 'Column mapping', state: `Revision r${mappingRevision} recorded`,
      detail: hasAction(run, 'READ_MAPPING')
        ? 'The saved mapping is available for review.'
        : 'A mapping revision is recorded; this response does not show it as available for review.',
      tone: 'complete',
    }
  } else if (status === 'SCANNED' && hasAction(run, 'EDIT_MAPPING')) {
    mapping = { title: 'Column mapping', state: 'Ready to map', detail: 'Review every source column and save the mapping on the server.', tone: 'active' }
  } else if (status === 'SCANNED') {
    mapping = { title: 'Column mapping', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
  } else if (endedWithoutNextStep(status)) {
    mapping = { title: 'Column mapping', state: 'No saved mapping reported', detail: 'This run ended without a mapping revision in the current response.', tone: 'attention' }
  } else {
    mapping = { title: 'Column mapping', state: 'Waiting for scan', detail: 'A mapping can be reviewed after the server scans the file.', tone: 'waiting' }
  }

  let validation: ImportStage
  if (status === 'VALIDATING') {
    validation = { title: 'Validation', state: 'Validation in progress', detail: 'The server reports that it is processing the current mapping.', tone: 'active' }
  } else if (validationComplete) {
    const completedBeforeEnd = status === 'FAILED_TERMINAL' || status === 'ABORTED'
    validation = {
      title: 'Validation', state: completedBeforeEnd ? `Validation r${validationRevision} completed before run ended` : `Validation r${validationRevision} completed`,
      detail: `${issueTotals(run)}${hasAction(run, 'READ_ISSUES') ? ' Issue results are listed as available.' : ' Issue reading is not listed as available in this response.'}`,
      tone: 'complete',
    }
  } else if (status === 'MAPPED' && mappingRevision > 0 && hasAction(run, 'VALIDATE')) {
    validation = { title: 'Validation', state: 'Ready to validate', detail: validationRevision > 0
      ? 'A previous validation revision does not prove that the current mapping was validated; the server lists validation as available.'
      : 'The authorized operator can validate the saved mapping.', tone: 'active' }
  } else if (status === 'MAPPED' && mappingRevision > 0) {
    validation = { title: 'Validation', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
  } else if (status === 'FAILED_RECOVERABLE') {
    validation = { title: 'Validation', state: 'Recovery required', detail: `Server recovery target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
  } else if (endedWithoutNextStep(status)) {
    validation = { title: 'Validation', state: 'No completed validation reported', detail: 'This run ended without evidence of a completed validation revision.', tone: 'attention' }
  } else if (mappingRevision > 0) {
    validation = { title: 'Validation', state: 'Current mapping not yet validated', detail: 'A previous validation revision does not prove that the current mapping was validated.', tone: 'waiting' }
  } else {
    validation = { title: 'Validation', state: 'Waiting for mapping', detail: 'Validation uses the saved server mapping revision.', tone: 'waiting' }
  }

  let preview: ImportStage
  if (status === 'VALIDATED' || status === 'VALIDATED_WITH_WARNINGS') {
    if (typeof run.blockingCount === 'number' && run.blockingCount > 0) {
      preview = { title: 'Preview', state: 'Blocked by validation issues', detail: `${run.blockingCount} blocking issues are reported by the server.`, tone: 'attention' }
    } else if (run.blockingCount === 0 && hasAction(run, 'CREATE_PREVIEW')) {
      preview = { title: 'Preview', state: 'Ready to create', detail: 'The server reports no blocking issues and lists preview creation as available.', tone: 'active' }
    } else if (run.blockingCount === undefined) {
      preview = { title: 'Preview', state: 'Not currently available', detail: 'The blocking issue total is missing, so this response cannot establish preview readiness.', tone: 'waiting' }
    } else {
      preview = { title: 'Preview', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
    }
  } else if (status === 'PREVIEWED' || status === 'READY_TO_COMMIT') {
    preview = previewPayloadAvailable
      ? { title: 'Preview', state: 'Exact preview available', detail: 'The current manifest and digest are reported, and the preview action is available.', tone: 'complete' }
      : hasPreviewProof
        ? { title: 'Preview', state: 'Preview evidence recorded', detail: 'The manifest and digest are recorded, but preview row data is not reported as available.', tone: 'complete' }
        : { title: 'Preview', state: 'Preview evidence incomplete', detail: 'The current response does not include both manifest and digest identifiers.', tone: 'waiting' }
  } else if (hasPreviewProof) {
    preview = { title: 'Preview', state: 'Preview evidence recorded', detail: 'A manifest and digest are retained as run evidence; this status does not establish that preview rows are available.', tone: 'complete' }
  } else if (endedWithoutNextStep(status) || status === 'FAILED_RECOVERABLE') {
    preview = { title: 'Preview', state: 'No current preview reported', detail: status === 'FAILED_RECOVERABLE'
      ? `Recovery target: ${run.retryStatus ?? 'not supplied'}.` : 'The run ended without a current preview in this response.', tone: 'attention' }
  } else {
    preview = { title: 'Preview', state: 'Waiting for validation', detail: 'A preview is created from a completed server validation.', tone: 'waiting' }
  }

  const statusImpliesConfirmation = Boolean(status && downstreamStatuses.has(status))
  let confirmation: ImportStage
  if (run.previewConfirmed === true || statusImpliesConfirmation) {
    confirmation = { title: 'Confirmation', state: 'Preview confirmation recorded', detail: statusImpliesConfirmation
      ? `The server reports ${status}; the run has advanced beyond preview confirmation.`
      : 'The exact preview has been confirmed on the server.', tone: 'complete' }
  } else if (status === 'PREVIEWED' && hasAction(run, 'CONFIRM_PREVIEW') && previewPayloadAvailable) {
    confirmation = { title: 'Confirmation', state: 'Exact preview awaits review', detail: 'Review the current preview and any warnings before confirming it.', tone: 'active' }
  } else if (status === 'PREVIEWED') {
    confirmation = { title: 'Confirmation', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
  } else if (status === 'FAILED_RECOVERABLE') {
    confirmation = { title: 'Confirmation', state: 'Recovery required', detail: `Server recovery target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
  } else if (endedWithoutNextStep(status)) {
    confirmation = { title: 'Confirmation', state: 'No current confirmation step', detail: 'This run ended without an actionable preview confirmation step.', tone: 'attention' }
  } else {
    confirmation = { title: 'Confirmation', state: 'Waiting for preview', detail: 'Confirmation is tied to the exact server preview.', tone: 'waiting' }
  }

  let approval: ImportStage
  if (!openingStock) {
    approval = { title: 'Independent count approval', state: 'Not required', detail: 'This import does not initialize opening stock.', tone: 'not-required' }
  } else if (run.countManifestId && run.approvalId) {
    approval = { title: 'Independent count approval', state: 'Approval recorded', detail: 'The run view includes count manifest and approval identifiers.', tone: 'complete' }
  } else if (status === 'PREVIEWED' && run.previewConfirmed === true && run.countManifestId && hasAction(run, 'APPROVE_CUTOVER')) {
    approval = { title: 'Independent count approval', state: 'Ready for independent approval', detail: 'The server lists approval for the confirmed count; it verifies actor independence when the action is submitted.', tone: 'active' }
  } else if (status === 'PREVIEWED' && run.previewConfirmed === true) {
    approval = { title: 'Independent count approval', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
  } else if (status && downstreamStatuses.has(status)) {
    approval = { title: 'Independent count approval', state: run.countManifestId || run.approvalId
      ? 'Approval evidence incomplete' : 'Approval evidence not included', detail: 'The run has advanced, but this response does not include the full count and approval evidence.', tone: 'waiting' }
  } else if (endedWithoutNextStep(status) || status === 'FAILED_RECOVERABLE') {
    approval = { title: 'Independent count approval', state: 'No current approval step', detail: status === 'FAILED_RECOVERABLE'
      ? `Recovery target: ${run.retryStatus ?? 'not supplied'}.` : 'The run ended without an actionable approval step.', tone: 'attention' }
  } else if (run.previewConfirmed === true) {
    approval = { title: 'Independent count approval', state: 'Approval evidence incomplete', detail: 'The confirmed opening count does not include a count manifest identifier.', tone: 'waiting' }
  } else {
    approval = { title: 'Independent count approval', state: 'Waiting for confirmed count preview', detail: 'Opening stock approval follows confirmation of the exact count preview.', tone: 'waiting' }
  }

  let activation: ImportStage
  if (status === 'COMMITTING') {
    activation = { title: 'Activation', state: 'Server operation in progress', detail: 'Check the durable run status before any recovery action.', tone: 'active' }
  } else if (status === 'COMMITTED' || status === 'RECONCILED') {
    activation = { title: 'Activation', state: 'Business activation recorded', detail: 'The server reports the committed business result.', tone: 'complete' }
  } else if (status === 'FAILED_RECOVERABLE') {
    activation = { title: 'Activation', state: 'Recovery required', detail: `Server recovery target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
  } else if (status === 'DUPLICATE') {
    activation = { title: 'Activation', state: 'No new activation', detail: 'Review the original run for its saved business outcome.', tone: 'attention' }
  } else if (status === 'FAILED_TERMINAL' || status === 'REJECTED' || status === 'ABORTED') {
    activation = { title: 'Activation', state: 'Run ended without activation', detail: 'The current run status does not report a committed business result.', tone: 'attention' }
  } else if (status === 'READY_TO_COMMIT' && hasAction(run, 'ACTIVATE')) {
    const exactReviewReady = previewPayloadAvailable && run.previewConfirmed === true
      && (!openingStock || Boolean(run.countManifestId && run.approvalId))
    activation = exactReviewReady
      ? { title: 'Activation', state: 'Ready for exact activation review', detail: 'The run action and exact preview evidence are present; the page still requires explicit confirmation before submission.', tone: 'active' }
      : { title: 'Activation', state: 'Exact review evidence incomplete', detail: 'The activation action is listed, but the current response does not include all preview and approval evidence needed for exact review.', tone: 'waiting' }
  } else if (status === 'READY_TO_COMMIT') {
    activation = { title: 'Activation', state: 'Not currently available', detail: actionUnavailableDetail, tone: 'waiting' }
  } else if (!status) {
    activation = { title: 'Activation', state: 'Status unavailable', detail: 'The current response does not include server run status.', tone: 'waiting' }
  } else {
    activation = { title: 'Activation', state: 'Waiting for confirmation', detail: 'Activation availability comes from the current server state and action hints.', tone: 'waiting' }
  }

  let outcome: ImportStage
  if (status === 'RECONCILED') {
    outcome = { title: 'Reconciliation and outcome', state: 'Reconciled by server', detail: 'The opening count has a saved reconciliation outcome.', tone: 'complete' }
  } else if (status === 'COMMITTED') {
    outcome = { title: 'Reconciliation and outcome', state: openingStock ? 'Business data committed' : 'Business outcome committed', detail: openingStock
      ? 'The run does not yet report a reconciliation status.' : 'Event delivery is tracked separately from business activation.', tone: openingStock ? 'active' : 'complete' }
  } else if (status === 'DUPLICATE') {
    outcome = { title: 'Reconciliation and outcome', state: 'Original outcome required', detail: 'This run did not create a new activation.', tone: 'attention' }
  } else if (status === 'FAILED_RECOVERABLE') {
    outcome = { title: 'Reconciliation and outcome', state: 'Recovery required', detail: `Server recovery target: ${run.retryStatus ?? 'not supplied'}.`, tone: 'attention' }
  } else if (status === 'FAILED_TERMINAL' || status === 'REJECTED' || status === 'ABORTED') {
    outcome = { title: 'Reconciliation and outcome', state: `Run ended · ${status}`, detail: 'No committed outcome is reported for this run.', tone: 'attention' }
  } else {
    outcome = { title: 'Reconciliation and outcome', state: 'Waiting for server outcome', detail: 'The durable outcome appears here after activation.', tone: 'waiting' }
  }

  return [upload, mapping, validation, preview, confirmation, approval, activation, outcome]
}

const toneClasses: Record<StageTone, string> = {
  complete: 'border-emerald-600/30 bg-emerald-500/5',
  active: 'border-primary/40 bg-primary/5',
  attention: 'border-destructive/30 bg-destructive/5',
  waiting: 'border-border bg-muted/20',
  'not-required': 'border-border bg-background',
}

export function ImportStageRail({ run }: { run: DataImportRunView }) {
  const stages = deriveImportStages(run)
  return <section aria-labelledby="import-stage-heading" className="space-y-4 rounded-2xl border border-border bg-card p-5 sm:p-6">
    <div>
      <h3 id="import-stage-heading" className="text-xl font-semibold">Run checkpoints</h3>
      <p className="mt-2 text-sm text-muted-foreground">This overview reflects saved server status and current action hints. It does not advance or confirm any step.</p>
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
