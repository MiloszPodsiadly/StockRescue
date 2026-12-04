import { QueryClient, QueryClientProvider } from '@tanstack/react-query'
import { render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { beforeEach, expect, it, vi } from 'vitest'
import type { Invitation, Member, StoreOption } from '@/api/access'
import { TenantRequests, TenantScope } from '../organizations/tenant-requests'
import { MembersPanel } from './members-panel'

const api = vi.hoisted(() => ({
  approve: vi.fn(), changeRole: vi.fn(), invite: vi.fn(), invitations: vi.fn(), members: vi.fn(),
  revokeInvitation: vi.fn(), revokeMembership: vi.fn(), revokeStoreGrant: vi.fn(), setStoreGrant: vi.fn(), stores: vi.fn(),
}))

vi.mock('@/api/access', () => ({
  approveMembership: api.approve, changeMemberRole: api.changeRole, inviteStaff: api.invite,
  listAccessStores: api.stores, listInvitations: api.invitations, listMembers: api.members,
  revokeInvitation: api.revokeInvitation, revokeMembership: api.revokeMembership,
  revokeStoreGrant: api.revokeStoreGrant, setStoreGrant: api.setStoreGrant,
}))

const member: Member = {
  id: 'membership-1', userId: 'user-1', email: 'colleague@example.com', role: 'MEMBER', state: 'ACTIVE', version: 3,
  plannedGrants: [], grants: [{ storeId: 'store-1', role: 'READ_ONLY_ANALYST', state: 'ACTIVE', version: 1 }],
  allowedActions: ['CHANGE_ROLE', 'SET_GRANT', 'REVOKE', 'REVOKE_GRANT'],
}
const invitation: Invitation = { id: 'invitation-1', email: 'pending@example.com', status: 'PENDING', expiresAt: '2027-01-02T03:04:05Z', version: 2 }
const store: StoreOption = { id: 'store-1', code: 'MAIN', name: 'Main store' }

function renderPanel() {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } })
  return render(<QueryClientProvider client={client}>
    <TenantScope.Provider value={['tenant', 'org-1', 'admin-1']}>
      <TenantRequests.Provider value={() => new AbortController().signal}>
        <MembersPanel organizationId="org-1" />
      </TenantRequests.Provider>
    </TenantScope.Provider>
  </QueryClientProvider>)
}

beforeEach(() => {
  vi.clearAllMocks()
  api.members.mockResolvedValue({ items: [member], hasMore: false })
  api.invitations.mockResolvedValue({ items: [invitation], hasMore: false })
  api.stores.mockResolvedValue({ items: [store], hasMore: false })
  api.changeRole.mockResolvedValue({})
  api.setStoreGrant.mockResolvedValue({})
  api.revokeInvitation.mockResolvedValue(undefined)
})

it('requires confirmation of promotion effects before changing organization role', async () => {
  const user = userEvent.setup()
  renderPanel()

  await user.click(await screen.findByRole('button', { name: 'Manage access for colleague@example.com' }))
  await user.selectOptions(screen.getByLabelText('Access operation'), 'CHANGE_ROLE')
  await user.selectOptions(screen.getByLabelText('New organization role'), 'ORG_ADMIN')
  await user.type(screen.getByLabelText('Reason for access change'), 'Role responsibilities changed')

  const apply = screen.getByRole('button', { name: 'Apply access change' })
  expect(apply).toBeDisabled()
  await user.click(screen.getByRole('checkbox', { name: 'I understand promoting colleague@example.com to Org Admin revokes their existing store grants.' }))
  expect(apply).toBeEnabled()
  await user.click(apply)

  await waitFor(() => expect(api.changeRole).toHaveBeenCalledWith('org-1', member, 'ORG_ADMIN', 'Role responsibilities changed', expect.any(AbortSignal)))
})

it('requires a store and role specific confirmation before granting access', async () => {
  const user = userEvent.setup()
  renderPanel()

  await user.click(await screen.findByRole('button', { name: 'Manage access for colleague@example.com' }))
  await user.selectOptions(screen.getByLabelText('Access operation'), 'SET_GRANT')
  await user.selectOptions(screen.getByLabelText('Store for access change'), 'store-1')
  await user.selectOptions(screen.getByLabelText('Store role'), 'INVENTORY_OPERATOR')
  await user.type(screen.getByLabelText('Reason for access change'), 'Inventory duties assigned')

  const apply = screen.getByRole('button', { name: 'Apply access change' })
  expect(apply).toBeDisabled()
  await user.click(screen.getByRole('checkbox', { name: 'I confirm granting Inventory Operator access to colleague@example.com at Main store.' }))
  await user.click(apply)

  await waitFor(() => expect(api.setStoreGrant).toHaveBeenCalledWith('org-1', member, 'store-1', 'INVENTORY_OPERATOR', 'Inventory duties assigned', expect.any(AbortSignal)))
})

it('requires explicit confirmation before revoking a pending invitation', async () => {
  const user = userEvent.setup()
  renderPanel()

  const invitationRow = await screen.findByText('pending@example.com')
  const row = invitationRow.closest('li')
  expect(row).not.toBeNull()
  await user.click(within(row!).getByRole('button', { name: 'Revoke invitation for pending@example.com' }))
  await user.type(screen.getByLabelText('Reason for revoking invitation'), 'Invitation was sent in error')

  const revoke = screen.getByRole('button', { name: 'Confirm invitation revocation' })
  expect(revoke).toBeDisabled()
  await user.click(screen.getByRole('checkbox', { name: 'I confirm revoking the pending invitation for pending@example.com.' }))
  await user.click(revoke)

  await waitFor(() => expect(api.revokeInvitation).toHaveBeenCalledWith('org-1', invitation, 'Invitation was sent in error', expect.any(AbortSignal)))
})


it('distinguishes active store grants from grants waiting for identity approval', async () => {
  api.members.mockResolvedValue({ items: [member, {
    ...member, id: 'membership-2', userId: 'user-2', email: 'new-colleague@example.com', state: 'PENDING',
    allowedActions: [], grants: [], plannedGrants: [{ storeId: 'store-1', role: 'INVENTORY_OPERATOR' }],
  }], hasMore: false })
  renderPanel()

  const table = await screen.findByRole('region', { name: 'Membership records' })
  expect(within(table).getByText('Pending identity review')).toBeInTheDocument()
  expect(within(table).getByText('Pending approval · not active')).toBeInTheDocument()
  expect(within(table).getByText(/Read-only Analyst/)).toBeInTheDocument()
  expect(within(table).getByText(/Inventory Operator/)).toBeInTheDocument()
  expect(within(table).getByText('No actions for current account')).toBeInTheDocument()
})
