import type { AnchorHTMLAttributes, ReactNode } from 'react'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { cleanup, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { components } from '@/api/schema'
import { OperationsOverview } from './operations-overview-page'
import { OrganizationAccessContext, OrganizationContext } from './organization-context'
import { TenantScope } from './tenant-requests'

const api = vi.hoisted(() => ({ listStores: vi.fn() }))
vi.mock('@/api/stores', () => ({ listStores: api.listStores }))
vi.mock('@/components/app-link', () => ({
  AppLink: ({ href, children, ...props }: AnchorHTMLAttributes<HTMLAnchorElement> & { href: string }) => <a href={href} {...props}>{children}</a>,
}))

type Permissions = components['schemas']['PermissionsResponse']
const organization = { id: 'org-1', name: 'Northside Cooperative', membershipId: 'membership-1', role: 'ORG_ADMIN' as const, createdAt: '2026-01-01T00:00:00Z' }
const storeActions = ['READ_STORE', 'READ_INVENTORY', 'READ_TRANSFERS'] as const
const administrator: Permissions = {
  organization,
  organizationActions: ['READ_ORGANIZATION', 'CREATE_STORE', 'READ_CATALOG', 'MANAGE_DATA_IMPORTS', 'MANAGE_ACCESS', 'MANAGE_TRANSPORT_LANES'],
  allStoreActions: [...storeActions],
  storeGrants: [],
}

function renderOverview(permissions: Permissions | null, children: ReactNode = <OperationsOverview />, accessError: unknown | null = null) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(<QueryClientProvider client={client}>
    <TenantScope value={['tenant', 'actor-1', organization.id]}>
      <OrganizationContext value={permissions?.organization ?? organization}>
        <OrganizationAccessContext value={{ permissions, loading: false, error: accessError }}>{children}</OrganizationAccessContext>
      </OrganizationContext>
    </TenantScope>
  </QueryClientProvider>)
}

function store(id: string) {
  return {
    id, code: id.toUpperCase(), name: `Store ${id}`, zoneId: 'Europe/Warsaw', active: true, version: 1,
    addressLine1: null, city: 'Warsaw', postalCode: null, countryCode: 'PL', importOnboarding: false,
    physicalConfigurationRequired: false, allowedActions: [...storeActions], createdAt: '2026-01-01T00:00:00Z', updatedAt: '2026-01-01T00:00:00Z',
  }
}

beforeEach(() => { vi.clearAllMocks() })
afterEach(() => { cleanup() })

it('keeps store summaries bounded and identifies a paginated preview without inventing totals', async () => {
  api.listStores.mockResolvedValue({ canCreate: true, canRegisterCandidateLots: false, hasMore: true, items: ['a', 'b', 'c', 'd'].map(store) })
  renderOverview(administrator)

  expect(await screen.findByText(/Showing 4 store records in this organization/)).toBeInTheDocument()
  expect(screen.getByText(/does not show an organization-wide total/)).toBeInTheDocument()
  expect(screen.getAllByRole('link', { name: 'Open inventory' })).toHaveLength(4)
  expect(screen.getByRole('link', { name: 'Review stock transfers' })).toHaveAttribute('href', '/organizations/org-1/transfers')
  expect(api.listStores).toHaveBeenCalledTimes(1)
  expect(api.listStores).toHaveBeenCalledWith('org-1', 'ALL', '', 0, expect.any(AbortSignal), 4)
})

it('does not request store records when the current permissions contain no store read grant', async () => {
  const memberPermissions: Permissions = {
    organization: { ...organization, role: 'MEMBER' },
    organizationActions: ['READ_ORGANIZATION', 'READ_CATALOG'],
    allStoreActions: [],
    storeGrants: [],
  }
  renderOverview(memberPermissions)

  expect(await screen.findByText('Store details are outside your current access')).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Review catalog and lot evidence' })).toBeInTheDocument()
  expect(screen.queryByRole('link', { name: 'Review data imports' })).not.toBeInTheDocument()
  expect(api.listStores).not.toHaveBeenCalled()
})

it('preserves the create-only store setup path on the overview', async () => {
  const setupPermissions: Permissions = {
    organization: { ...organization, role: 'MEMBER' },
    organizationActions: ['READ_ORGANIZATION', 'CREATE_STORE'],
    allStoreActions: [],
    storeGrants: [],
  }
  renderOverview(setupPermissions)

  expect(await screen.findByText('Store details are outside your current access')).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Set up or manage stores' })).toHaveAttribute('href', '/organizations/org-1/stores')
  expect(screen.getByRole('link', { name: 'Open stores' })).toHaveAttribute('href', '/organizations/org-1/stores')
  expect(api.listStores).not.toHaveBeenCalled()
})

it('offers a verified first-store setup only when the complete organization scope is empty', async () => {
  api.listStores.mockResolvedValue({ canCreate: true, canRegisterCandidateLots: false, hasMore: false, items: [] })
  renderOverview(administrator)

  expect(await screen.findByRole('heading', { name: 'No stores have been set up yet' })).toBeInTheDocument()
  expect(screen.getByText(/No store records are available in this organization yet/)).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Create a store' })).toHaveAttribute('href', '/organizations/org-1/stores')
})

it('keeps authorized module actions available when the bounded store summary fails', async () => {
  api.listStores.mockRejectedValue(new Error('Store service unavailable'))
  renderOverview(administrator)

  expect(await screen.findByRole('heading', { name: 'Store summary unavailable' })).toBeInTheDocument()
  expect(screen.getByRole('button', { name: 'Try again' })).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Review data imports' })).toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Manage members and access' })).toBeInTheDocument()
  expect(screen.queryByText(/No store records are available/)).not.toBeInTheDocument()
})
