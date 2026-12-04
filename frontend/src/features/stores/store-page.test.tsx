import { cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import type { Store } from '@/api/stores'
import { StorePage } from './store-page'

const api = vi.hoisted(() => ({ getStore: vi.fn(), archiveStore: vi.fn() }))

vi.mock('@/api/stores', () => api)
vi.mock('@tanstack/react-router', () => ({ useParams: () => ({ organizationId: 'org', storeId: 'store' }) }))
vi.mock('@/components/app-link', () => ({ AppLink: ({ href, children, ...props }: React.ComponentProps<'a'> & { href: string }) => <a href={href} {...props}>{children}</a> }))
vi.mock('../organizations/organization-page', () => ({ OrganizationPage: ({ children }: React.PropsWithChildren) => <>{children}</> }))
vi.mock('../organizations/tenant-requests', () => ({
  useTenantKey: () => ['tenant', 'actor', 'org'],
  useTenantRequests: () => () => new AbortController().signal,
}))

const currentStore = {
  id: 'store', code: 'NORTH', name: 'North store', active: true, zoneId: 'Europe/Warsaw',
  addressLine1: 'Main Street 1', city: 'Warsaw', postalCode: '00-001', countryCode: 'PL',
  importOnboarding: false, physicalConfigurationRequired: false, version: 3,
  allowedActions: ['READ_STORE', 'READ_INVENTORY', 'EDIT_STORE', 'ARCHIVE_STORE'],
} as unknown as Store

afterEach(cleanup)
beforeEach(() => {
  vi.resetAllMocks()
  api.getStore.mockResolvedValue(currentStore)
  api.archiveStore.mockResolvedValue({ ...currentStore, active: false, allowedActions: ['READ_STORE'] })
})

function renderStore() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false, staleTime: Infinity }, mutations: { retry: false } } })
  render(<QueryClientProvider client={client}><StorePage /></QueryClientProvider>)
  return userEvent.setup()
}

it('gates inventory and management links by store actions', async () => {
  api.getStore.mockResolvedValue({ ...currentStore, allowedActions: ['READ_STORE'] })
  renderStore()

  await screen.findByRole('heading', { name: 'North store' })
  expect(screen.getByRole('link', { name: 'Storage zones' })).toHaveAttribute('href', '/organizations/org/stores/store/storage-zones')
  expect(screen.getByRole('link', { name: 'Storage locations' })).toHaveAttribute('href', '/organizations/org/stores/store/storage-locations')
  expect(screen.queryByRole('link', { name: 'Inventory' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Edit store' })).not.toBeInTheDocument()
  expect(screen.queryByRole('button', { name: 'Deactivate store' })).not.toBeInTheDocument()
})

it('requires explicit confirmation and explains transfer restrictions and retained history before deactivation', async () => {
  const user = renderStore()
  await screen.findByRole('heading', { name: 'North store' })

  expect(screen.getByRole('link', { name: 'Inventory' })).toHaveAttribute('href', '/organizations/org/stores/store/inventory')
  await user.click(screen.getByRole('button', { name: 'Deactivate store' }))
  expect(screen.getByText(/Complete or reconcile open transfers first/)).toBeVisible()
  expect(screen.getByText(/this action does not delete the store/i)).toBeVisible()

  const confirm = screen.getByRole('button', { name: 'Confirm deactivation' })
  expect(confirm).toBeDisabled()
  await user.type(screen.getByLabelText('Reason for deactivation'), 'Complete final transfers before closure')
  await user.click(screen.getByRole('checkbox', { name: 'I confirm this store should be deactivated.' }))
  await user.click(confirm)

  await waitFor(() => expect(api.archiveStore).toHaveBeenCalledWith('org', currentStore, 'Complete final transfers before closure', expect.any(AbortSignal)))
})

it('hides store details and tools when the scoped store request is forbidden', async () => {
  api.getStore.mockRejectedValue(new Error('Store unavailable'))
  renderStore()

  await screen.findByRole('heading', { name: 'Store unavailable' })
  expect(screen.queryByText('NORTH')).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: 'Storage zones' })).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: 'Inventory' })).not.toBeInTheDocument()
})
