import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { act, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import type { DataImportRunView } from '@/api/data-imports'
import { TenantRequests, TenantScope } from '../organizations/tenant-requests'
import { DataImportRunPage } from './data-import-run-page'

const ids = vi.hoisted(() => ({ organizationId: 'org-1', runId: 'run-1' }))
const api = vi.hoisted(() => ({
  abort: vi.fn(), activate: vi.fn(), approve: vi.fn(), confirm: vi.fn(), createPreview: vi.fn(), download: vi.fn(),
  delivery: vi.fn(), mapping: vi.fn(), outcome: vi.fn(), preview: vi.fn(), run: vi.fn(), template: vi.fn(),
  issues: vi.fn(), saveMapping: vi.fn(), validate: vi.fn(),
}))

vi.mock('@tanstack/react-router', () => ({ useParams: () => ids }))
vi.mock('../organizations/organization-page', async () => {
  const React = await import('react')
  return { OrganizationPage: ({ children }: { children: React.ReactNode }) => React.createElement(React.Fragment, null, children) }
})
vi.mock('@/components/app-link', () => ({ AppLink: ({ href, children, ...props }: React.ComponentProps<'a'>) => <a href={href} {...props}>{children}</a> }))
vi.mock('@/api/data-imports', () => ({
  abortImportRun: api.abort, activateImportRun: api.activate, approveImportCutover: api.approve,
  confirmImportPreview: api.confirm, createImportPreview: api.createPreview,
  downloadImportIssueReport: api.download, getImportEventDelivery: api.delivery, getImportMapping: api.mapping,
  getImportActivationOutcome: api.outcome, getImportPreview: api.preview, getImportRun: api.run,
  getImportTemplate: api.template, listImportIssues: api.issues, saveImportMapping: api.saveMapping,
  validateImportRun: api.validate,
}))

function importRun(overrides: Partial<DataImportRunView> = {}): DataImportRunView {
  return {
    runId: ids.runId, dataset: 'DAILY_SALES', status: 'ABORTED', version: 3, fileName: 'sales.csv',
    validationRevision: 7, blockingCount: 1, warningCount: 0, headers: ['source_reference'], rows: [],
    allowedActions: ['READ_RUN', 'READ_ISSUES', 'DOWNLOAD_ISSUE_REPORT'], ...overrides,
  }
}

function renderPage(scope: readonly ['tenant', string, string] = ['tenant', ids.organizationId, 'actor-1']) {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  const rendered = render(<QueryClientProvider client={queryClient}>
    <TenantScope.Provider value={scope}>
      <TenantRequests.Provider value={() => new AbortController().signal}>
        <DataImportRunPage />
      </TenantRequests.Provider>
    </TenantScope.Provider>
  </QueryClientProvider>)
  return { ...rendered, queryClient }
}

beforeEach(() => {
  vi.clearAllMocks()
  api.run.mockResolvedValue(importRun())
  api.template.mockResolvedValue({ fields: [], requiredFields: [] })
  api.issues.mockResolvedValue({ items: [{ id: 'issue-1', code: 'INVALID_VALUE', severity: 'ERROR',
    recordNumber: 2, fieldKey: 'source_reference', safeMessage: 'Review the source reference.' }], hasMore: false })
  api.download.mockRejectedValue(new Error('report download unavailable'))
})

it('shows and exports the server-authorized ABORTED validation report at its saved revision without a preview digest', async () => {
  const user = userEvent.setup()
  renderPage()

  const report = await screen.findByRole('region', { name: 'Validation issues' })
  expect(await within(report).findByText('Review the source reference.')).toBeInTheDocument()
  expect(api.issues).toHaveBeenCalledWith(ids.organizationId, ids.runId,
    expect.objectContaining({ validationRevision: 7, limit: 50 }), expect.any(AbortSignal))

  await user.click(within(report).getByRole('button', { name: 'Download filtered CSV page' }))
  await waitFor(() => expect(api.download).toHaveBeenCalledWith(ids.organizationId, ids.runId,
    expect.objectContaining({ validationRevision: 7, limit: 500 }), expect.any(AbortSignal)))
})

it('does not fetch or display cached issue data after READ_ISSUES is revoked', async () => {
  api.run.mockResolvedValueOnce(importRun()).mockResolvedValueOnce(importRun({ allowedActions: ['READ_RUN'] }))
  const { queryClient } = renderPage()
  const report = await screen.findByRole('region', { name: 'Validation issues' })
  expect(await within(report).findByText('Review the source reference.')).toBeInTheDocument()
  expect(api.issues).toHaveBeenCalledTimes(1)

  await act(async () => {
    await queryClient.invalidateQueries({ queryKey: ['tenant', ids.organizationId, 'actor-1', 'data-import-run', ids.runId] })
  })

  await waitFor(() => expect(screen.queryByRole('region', { name: 'Validation issues' })).not.toBeInTheDocument())
  expect(screen.queryByText('Review the source reference.')).not.toBeInTheDocument()
  expect(api.issues).toHaveBeenCalledTimes(1)
})

it('does not reuse issue rows when the server advances the validation revision', async () => {
  api.run.mockResolvedValueOnce(importRun()).mockResolvedValueOnce(importRun({ validationRevision: 8 }))
  api.issues.mockResolvedValueOnce({ items: [{ id: 'old-issue', code: 'OLD_RESULT', severity: 'ERROR',
    recordNumber: 2, fieldKey: 'source_reference', safeMessage: 'Old validation result.' }], hasMore: false })
    .mockResolvedValueOnce({ items: [{ id: 'new-issue', code: 'NEW_RESULT', severity: 'ERROR',
      recordNumber: 3, fieldKey: 'source_reference', safeMessage: 'New validation result.' }], hasMore: false })
  const { queryClient } = renderPage()
  expect(await screen.findByText('Old validation result.')).toBeInTheDocument()

  await act(async () => {
    await queryClient.invalidateQueries({ queryKey: ['tenant', ids.organizationId, 'actor-1', 'data-import-run', ids.runId] })
  })

  expect(await screen.findByText('New validation result.')).toBeInTheDocument()
  expect(screen.queryByText('Old validation result.')).not.toBeInTheDocument()
  expect(api.issues).toHaveBeenNthCalledWith(2, ids.organizationId, ids.runId,
    expect.objectContaining({ validationRevision: 8, limit: 50 }), expect.any(AbortSignal))
})

it('isolates cached issue rows when the active actor changes', async () => {
  api.run.mockResolvedValueOnce(importRun()).mockResolvedValueOnce(importRun({ allowedActions: ['READ_RUN'] }))
  const { queryClient, rerender } = renderPage()
  expect(await screen.findByText('Review the source reference.')).toBeInTheDocument()

  rerender(<QueryClientProvider client={queryClient}>
    <TenantScope.Provider value={['tenant', ids.organizationId, 'actor-2']}>
      <TenantRequests.Provider value={() => new AbortController().signal}>
        <DataImportRunPage />
      </TenantRequests.Provider>
    </TenantScope.Provider>
  </QueryClientProvider>)

  await waitFor(() => expect(api.run).toHaveBeenCalledTimes(2))
  await screen.findByText('sales.csv')
  expect(screen.queryByText('Review the source reference.')).not.toBeInTheDocument()
  expect(screen.queryByRole('region', { name: 'Validation issues' })).not.toBeInTheDocument()
  expect(api.issues).toHaveBeenCalledTimes(1)
})

it('requires READ_ISSUES and separately gates CSV export', async () => {
  api.run.mockResolvedValueOnce(importRun({ allowedActions: ['READ_RUN'] }))
  const denied = renderPage()
  await screen.findByText('sales.csv')
  expect(screen.queryByRole('region', { name: 'Validation issues' })).not.toBeInTheDocument()
  expect(api.issues).not.toHaveBeenCalled()
  denied.unmount()

  api.run.mockResolvedValueOnce(importRun({ allowedActions: ['READ_RUN', 'READ_ISSUES'] }))
  renderPage()
  const report = await screen.findByRole('region', { name: 'Validation issues' })
  expect(await within(report).findByText('Review the source reference.')).toBeInTheDocument()
  expect(within(report).queryByRole('button', { name: 'Download filtered CSV page' })).not.toBeInTheDocument()
})

it.each(['DUPLICATE', 'FAILED_RECOVERABLE'] as const)('%s keeps server-authorized validation issues visible', async status => {
  api.run.mockResolvedValue(importRun({ status, retryStatus: status === 'FAILED_RECOVERABLE' ? 'VALIDATED' : undefined }))
  renderPage()
  const report = await screen.findByRole('region', { name: 'Validation issues' })
  expect(await within(report).findByText('Review the source reference.')).toBeInTheDocument()
})

it.each([
  { dataset: 'OPENING_STOCK' as const, maximumLength: 200 },
  { dataset: 'DAILY_SALES' as const, maximumLength: 256 },
  { dataset: 'AVAILABILITY' as const, maximumLength: 256 },
])('displays the server-provided $dataset field limit in its mapping row', async ({ dataset, maximumLength }) => {
  api.run.mockResolvedValue(importRun({ dataset, status: 'MAPPED', validationRevision: 0, mappingRevision: 0,
    headers: ['source_reference'], rows: [{ recordNumber: 1, values: { source_reference: 'daily-report-1' } }],
    allowedActions: ['READ_RUN', 'EDIT_MAPPING'] }))
  api.template.mockResolvedValue({ requiredFields: ['source_reference'], fields: [
    { key: 'source_reference', kind: 'TEXT', required: true, maximumLength },
  ] })
  renderPage()

  expect(await screen.findByText(`Maximum length: ${maximumLength} UTF-16 code units after trimming. The server rejects longer values; it never truncates them.`)).toBeInTheDocument()
})

it('omits the field-limit hint when metadata is absent on a compatible older response', async () => {
  api.run.mockResolvedValue(importRun({ status: 'MAPPED', validationRevision: 0, mappingRevision: 0,
    headers: ['source_reference'], rows: [{ recordNumber: 1, values: { source_reference: 'daily-report-1' } }],
    allowedActions: ['READ_RUN', 'EDIT_MAPPING'] }))
  api.template.mockResolvedValue({ requiredFields: ['source_reference'], fields: [
    { key: 'source_reference', kind: 'TEXT', required: true },
  ] })
  renderPage()

  await screen.findByLabelText('Canonical target')
  expect(screen.queryByText(/Maximum length:/)).not.toBeInTheDocument()
})
