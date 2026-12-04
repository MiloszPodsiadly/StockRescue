import { render, screen, within } from '@testing-library/react'
import { expect, it } from 'vitest'
import type { DataImportRunView } from '@/api/data-imports'
import { ImportStageRail } from './import-stage-rail'

function importRun(overrides: Partial<DataImportRunView> = {}): DataImportRunView {
  return {
    runId: 'run-1', dataset: 'PRODUCTS', status: 'SCANNED', version: 1,
    allowedActions: ['READ_RUN', 'EDIT_MAPPING'], ...overrides,
  }
}

it('shows mapping availability from the saved server state and current actions', () => {
  const run = importRun()
  render(<ImportStageRail run={run} />)

  const rail = screen.getByRole('region', { name: 'Run checkpoints' })
  expect(within(rail).getByText('Ready to map')).toBeInTheDocument()
  expect(within(rail).getByText('Waiting for mapping')).toBeInTheDocument()
  expect(within(rail).getByText('This overview reflects saved server status and current permissions. It does not advance or confirm any step.')).toBeInTheDocument()
})

it('keeps independent approval separate from exact preview confirmation and activation', () => {
  render(<ImportStageRail run={importRun({
    dataset: 'OPENING_STOCK', status: 'PREVIEWED', mappingRevision: 2, validationRevision: 3,
    previewManifestId: 'manifest-1', previewSha256: 'digest-1', previewConfirmed: true,
    countManifestId: 'count-1', allowedActions: ['READ_RUN', 'READ_PREVIEW', 'ACTIVATE'],
  })} />)

  const rail = screen.getByRole('region', { name: 'Run checkpoints' })
  expect(within(rail).getByText('Preview confirmation recorded')).toBeInTheDocument()
  expect(within(rail).getByText('Different approver required')).toBeInTheDocument()
  expect(within(rail).getByText('Waiting for confirmation')).toBeInTheDocument()
  expect(within(rail).queryByText('Activation permission present')).not.toBeInTheDocument()
})

it('shows saved validation results as restricted after issue access is revoked', () => {
  render(<ImportStageRail run={importRun({
    status: 'VALIDATED_WITH_WARNINGS', mappingRevision: 2, validationRevision: 4,
    blockingCount: 0, warningCount: 2, allowedActions: ['READ_RUN'],
  })} />)

  const rail = screen.getByRole('region', { name: 'Run checkpoints' })
  expect(within(rail).getByText('Results · access restricted')).toBeInTheDocument()
  expect(within(rail).getByText('A validation revision exists, but current access does not allow reading its issues.')).toBeInTheDocument()
})

it('does not present missing server issue totals as zero', () => {
  render(<ImportStageRail run={importRun({
    status: 'VALIDATED', mappingRevision: 2, validationRevision: 4, allowedActions: ['READ_RUN', 'READ_ISSUES'],
  })} />)

  const rail = screen.getByRole('region', { name: 'Run checkpoints' })
  expect(within(rail).getByText('The run response does not include issue totals.')).toBeInTheDocument()
  expect(within(rail).queryByText('0 blocking issues · 0 warnings from the server.')).not.toBeInTheDocument()
})
