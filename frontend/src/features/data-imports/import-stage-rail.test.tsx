import { cleanup, render, screen, within } from '@testing-library/react'
import { expect, it } from 'vitest'
import type { DataImportRunView } from '@/api/data-imports'
import { ImportStageRail } from './import-stage-rail'

type ImportStatus = NonNullable<DataImportRunView['status']>

function importRun(overrides: Partial<DataImportRunView> = {}): DataImportRunView {
  return {
    runId: 'run-1', dataset: 'PRODUCTS', status: 'SCANNED', version: 1,
    allowedActions: ['READ_RUN', 'EDIT_MAPPING'], ...overrides,
  }
}

function renderRail(run: DataImportRunView) {
  render(<ImportStageRail run={run} />)
  return within(screen.getByRole('region', { name: 'Run checkpoints' }))
}

const statusCases: Array<{ status: ImportStatus, overrides: Partial<DataImportRunView>, expected: string }> = [
  { status: 'SCANNED', overrides: { allowedActions: ['READ_RUN', 'EDIT_MAPPING'] }, expected: 'Ready to map' },
  { status: 'MAPPED', overrides: { mappingRevision: 2, validationRevision: 3, allowedActions: ['READ_RUN', 'READ_MAPPING', 'VALIDATE'] }, expected: 'Ready to validate' },
  { status: 'VALIDATING', overrides: { mappingRevision: 2, validationRevision: 3, allowedActions: ['READ_RUN'] }, expected: 'Validation in progress' },
  { status: 'VALIDATED', overrides: { mappingRevision: 2, validationRevision: 4, blockingCount: 0, warningCount: 0, allowedActions: ['READ_RUN', 'READ_ISSUES', 'CREATE_PREVIEW'] }, expected: 'Ready to create' },
  { status: 'VALIDATED_WITH_WARNINGS', overrides: { mappingRevision: 2, validationRevision: 4, blockingCount: 0, warningCount: 1, allowedActions: ['READ_RUN', 'READ_ISSUES', 'CREATE_PREVIEW'] }, expected: 'Ready to create' },
  { status: 'PREVIEWED', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: false, allowedActions: ['READ_RUN', 'READ_PREVIEW', 'CONFIRM_PREVIEW'] }, expected: 'Exact preview awaits review' },
  { status: 'READY_TO_COMMIT', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true, allowedActions: ['READ_RUN', 'READ_PREVIEW', 'ACTIVATE'] }, expected: 'Ready for exact activation review' },
  { status: 'COMMITTING', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true, allowedActions: ['READ_RUN'] }, expected: 'Server operation in progress' },
  { status: 'COMMITTED', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true, allowedActions: ['READ_RUN', 'READ_EVENT_DELIVERY'] }, expected: 'Business outcome committed' },
  { status: 'RECONCILED', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true, allowedActions: ['READ_RUN', 'READ_EVENT_DELIVERY'] }, expected: 'Reconciled by server' },
  { status: 'DUPLICATE', overrides: { mappingRevision: 2, validationRevision: 4, previewManifestId: 'manifest-1', previewSha256: 'digest-1', allowedActions: ['READ_RUN', 'RECOVER_ACTIVATION_OUTCOME'] }, expected: 'No new activation' },
  { status: 'FAILED_RECOVERABLE', overrides: { mappingRevision: 2, validationRevision: 4, retryStatus: 'PREVIEWED', allowedActions: ['READ_RUN'] }, expected: 'Recovery required' },
  { status: 'FAILED_TERMINAL', overrides: { allowedActions: ['READ_RUN'] }, expected: 'Run ended without activation' },
  { status: 'REJECTED', overrides: { allowedActions: ['READ_RUN'] }, expected: 'Run ended without activation' },
  { status: 'ABORTED', overrides: { allowedActions: ['READ_RUN'] }, expected: 'Run ended without activation' },
]

it.each(statusCases)('$status projects server status without inventing a next action', ({ status, overrides, expected }) => {
  const rail = renderRail(importRun({ status, ...overrides }))
  expect(rail.getAllByText(expected).length).toBeGreaterThan(0)
})

it('does not treat an old validation revision as current after remapping', () => {
  const rail = renderRail(importRun({
    status: 'MAPPED', mappingRevision: 3, validationRevision: 2,
    allowedActions: ['READ_RUN', 'READ_MAPPING', 'VALIDATE'],
  }))

  expect(rail.getByText('Ready to validate')).toBeInTheDocument()
  expect(rail.getByText('A previous validation revision does not prove that the current mapping was validated; the server lists validation as available.')).toBeInTheDocument()
  expect(rail.queryByText('Validation r2 completed')).not.toBeInTheDocument()
})

it('does not infer permission denial from a missing action list', () => {
  const rail = renderRail(importRun({ status: 'SCANNED', allowedActions: undefined }))

  expect(rail.getByText('Not currently available')).toBeInTheDocument()
  expect(rail.getByText('The current run view does not report this step as available.')).toBeInTheDocument()
  expect(rail.queryByText(/permission|access restricted|denied/i)).not.toBeInTheDocument()
})

it('reports blocking validation issues as the reason preview cannot proceed', () => {
  const rail = renderRail(importRun({
    status: 'VALIDATED', mappingRevision: 2, validationRevision: 4,
    blockingCount: 2, warningCount: 1, allowedActions: ['READ_RUN', 'READ_ISSUES'],
  }))

  expect(rail.getByText('Blocked by validation issues')).toBeInTheDocument()
  expect(rail.getByText('2 blocking issues are reported by the server.')).toBeInTheDocument()
})

it('does not claim preview readiness when the blocking total is absent', () => {
  const rail = renderRail(importRun({
    status: 'VALIDATED', mappingRevision: 2, validationRevision: 4,
    warningCount: 0, allowedActions: ['READ_RUN', 'READ_ISSUES', 'CREATE_PREVIEW'],
  }))

  expect(rail.getByText('Not currently available')).toBeInTheDocument()
  expect(rail.getByText('The blocking issue total is missing, so this response cannot establish preview readiness.')).toBeInTheDocument()
  expect(rail.queryByText('Ready to create')).not.toBeInTheDocument()
})

it('separates retained preview proof from a readable preview payload', () => {
  const rail = renderRail(importRun({
    status: 'COMMITTED', mappingRevision: 2, validationRevision: 4,
    previewManifestId: 'manifest-1', previewSha256: 'digest-1', allowedActions: ['READ_RUN', 'READ_EVENT_DELIVERY'],
  }))

  expect(rail.getByText('Preview evidence recorded')).toBeInTheDocument()
  expect(rail.getByText('A manifest and digest are retained as run evidence; this status does not establish that preview rows are available.')).toBeInTheDocument()
  expect(rail.queryByText('Exact preview available')).not.toBeInTheDocument()
})

it('does not turn a missing issue action into an access denial', () => {
  const rail = renderRail(importRun({
    status: 'VALIDATED_WITH_WARNINGS', mappingRevision: 2, validationRevision: 4,
    blockingCount: 0, warningCount: 2, allowedActions: ['READ_RUN'],
  }))

  expect(rail.getByText('Validation r4 completed')).toBeInTheDocument()
  expect(rail.getByText('0 blocking issues · 2 warnings from the server. Issue reading is not listed as available in this response.')).toBeInTheDocument()
  expect(rail.queryByText(/access restricted|permission denied/i)).not.toBeInTheDocument()
})

it('does not infer a specific approver restriction from a missing approval action', () => {
  const rail = renderRail(importRun({
    dataset: 'OPENING_STOCK', status: 'PREVIEWED', mappingRevision: 2, validationRevision: 4,
    previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true,
    countManifestId: 'count-1', allowedActions: ['READ_RUN', 'READ_PREVIEW'],
  }))

  expect(rail.getByText('Not currently available')).toBeInTheDocument()
  expect(rail.queryByText(/different approver required/i)).not.toBeInTheDocument()
})

it('shows opening count approval only when its exact action and count evidence are present', () => {
  const rail = renderRail(importRun({
    dataset: 'OPENING_STOCK', status: 'PREVIEWED', mappingRevision: 2, validationRevision: 4,
    previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true,
    countManifestId: 'count-1', allowedActions: ['READ_RUN', 'READ_PREVIEW', 'APPROVE_CUTOVER'],
  }))

  expect(rail.getByText('Ready for independent approval')).toBeInTheDocument()
  expect(rail.getByText('The server lists approval for the confirmed count; it verifies actor independence when the action is submitted.')).toBeInTheDocument()
})

it('keeps opening activation unavailable for review when approval evidence is incomplete', () => {
  const rail = renderRail(importRun({
    dataset: 'OPENING_STOCK', status: 'READY_TO_COMMIT', mappingRevision: 2, validationRevision: 4,
    previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true,
    allowedActions: ['READ_RUN', 'READ_PREVIEW', 'ACTIVATE'],
  }))

  expect(rail.getByText('Exact review evidence incomplete')).toBeInTheDocument()
  expect(rail.getByText('Approval evidence not included')).toBeInTheDocument()
})

it('preserves partial issue totals without defaulting missing values to zero', () => {
  const rail = renderRail(importRun({
    status: 'VALIDATED', mappingRevision: 2, validationRevision: 4,
    blockingCount: 0, allowedActions: ['READ_RUN', 'READ_ISSUES'],
  }))

  expect(rail.getByText('0 blocking issues; warning total not included in this response. Issue results are listed as available.')).toBeInTheDocument()
  expect(rail.queryByText(/0 warnings/)).not.toBeInTheDocument()
})

it('uses preview evidence to describe completed validation before an aborted run ended', () => {
  const rail = renderRail(importRun({
    status: 'ABORTED', mappingRevision: 2, validationRevision: 4,
    previewSha256: 'digest-1', allowedActions: ['READ_RUN', 'READ_ISSUES'],
  }))

  expect(rail.getByText('Validation r4 completed before run ended')).toBeInTheDocument()
})

it('never offers ordinary next steps for terminal, duplicate or recoverable states', () => {
  const nonActionableStatuses: ImportStatus[] = [
    'COMMITTED', 'RECONCILED', 'DUPLICATE', 'FAILED_RECOVERABLE', 'FAILED_TERMINAL', 'REJECTED', 'ABORTED',
  ]
  for (const status of nonActionableStatuses) {
    const rail = renderRail(importRun({
      status, mappingRevision: 2, validationRevision: 2, retryStatus: 'MAPPED',
      allowedActions: ['READ_RUN', 'EDIT_MAPPING', 'VALIDATE', 'CREATE_PREVIEW', 'CONFIRM_PREVIEW'],
    }))
    expect(rail.queryByText(/Ready to map|Ready to validate|Ready to create|awaits review|Ready for exact activation review/), status).not.toBeInTheDocument()
    cleanup()
  }
})
