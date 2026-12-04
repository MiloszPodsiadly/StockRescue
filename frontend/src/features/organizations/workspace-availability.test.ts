import { expect, it } from 'vitest'
import type { components } from '@/api/schema'
import type { Organization } from '@/api/organizations'
import { projectWorkspaceAvailability } from './workspace-availability'

type Permissions = components['schemas']['PermissionsResponse']
type AccessState = NonNullable<Parameters<typeof projectWorkspaceAvailability>[1]>
const organization: Organization = { id: 'org-1', name: 'Northside Cooperative', membershipId: 'member-1', role: 'ORG_ADMIN', createdAt: '2026-01-01T00:00:00Z' }
const permissions: Permissions = {
  organization,
  organizationActions: ['READ_ORGANIZATION', 'CREATE_STORE', 'READ_CATALOG', 'MANAGE_DATA_IMPORTS', 'MANAGE_ACCESS', 'MANAGE_TRANSPORT_LANES'],
  allStoreActions: ['READ_STORE', 'READ_INVENTORY', 'READ_TRANSFERS'], storeGrants: [],
}

function access(overrides: Partial<AccessState> = {}): AccessState {
  return { permissions, loading: false, error: null, ...overrides }
}

const unavailableCases: Array<{ label: string, expectedOrganization: Organization | null, state: Partial<AccessState> }> = [
  { label: 'missing permissions', expectedOrganization: organization, state: { permissions: null } },
  { label: 'loading permissions', expectedOrganization: organization, state: { loading: true } },
  { label: 'failed permissions', expectedOrganization: organization, state: { error: new Error('Access refresh failed') } },
  { label: 'mismatched organization', expectedOrganization: { ...organization, id: 'org-2' }, state: {} },
  { label: 'mismatched membership', expectedOrganization: { ...organization, membershipId: 'old-membership' }, state: {} },
  { label: 'mismatched role', expectedOrganization: { ...organization, role: 'MEMBER' }, state: {} },
  { label: 'missing organization read action', expectedOrganization: organization, state: { permissions: { ...permissions, organizationActions: [] } } },
]

it.each(unavailableCases)('fails closed for $label', ({ expectedOrganization, state }) => {
  const projection = projectWorkspaceAvailability(expectedOrganization, access(state), 'store-1')

  expect(projection.permissions).toBeNull()
  expect(projection.operationsOverview).toBe(false)
  expect(projection.catalog).toBe(false)
  expect(projection.stores).toBe(false)
  expect(projection.transfers).toBe(false)
  expect(projection.dataImports).toBe(false)
  expect(projection.historicalTransfers).toBe(false)
  expect(projection.transportLanes).toBe(false)
  expect(projection.members).toBe(false)
  expect(projection.settings).toBe(false)
  expect(projection.currentStore).toBeNull()
})

it('preserves create-only store setup without inventing read access', () => {
  const setupOnly: Permissions = { ...permissions, organizationActions: ['READ_ORGANIZATION', 'CREATE_STORE'], allStoreActions: [], storeGrants: [] }
  const projection = projectWorkspaceAvailability(organization, access({ permissions: setupOnly }))

  expect(projection.stores).toBe(true)
  expect(projection.canCreateStore).toBe(true)
  expect(projection.canReadStores).toBe(false)
  expect(projection.dataImports).toBe(false)
})

it('keeps store-scoped grants within the selected store and preserves read-only modules', () => {
  const storeScoped: Permissions = {
    ...permissions,
    organizationActions: ['READ_ORGANIZATION'],
    allStoreActions: [],
    storeGrants: [{ storeId: 'store-a', role: 'READ_ONLY_ANALYST', actions: ['READ_STORE', 'READ_INVENTORY', 'READ_TRANSFERS'] }],
  }
  const selected = projectWorkspaceAvailability(organization, access({ permissions: storeScoped }), 'store-a')
  const otherStore = projectWorkspaceAvailability(organization, access({ permissions: storeScoped }), 'store-b')

  expect(selected.stores).toBe(true)
  expect(selected.canCreateStore).toBe(false)
  expect(selected.dataImports).toBe(true)
  expect(selected.transfers).toBe(true)
  expect(selected.catalog).toBe(false)
  expect(selected.currentStore).toEqual({ id: 'store-a', canReadStore: true, canReadInventory: true })
  expect(otherStore.currentStore).toEqual({ id: 'store-b', canReadStore: false, canReadInventory: false })
})

it('removes revoked module links while preserving account-level recovery outside this projection', () => {
  const revoked: Permissions = { ...permissions, organizationActions: ['READ_ORGANIZATION'], allStoreActions: [], storeGrants: [] }
  const projection = projectWorkspaceAvailability(organization, access({ permissions: revoked }))

  expect(projection.operationsOverview).toBe(true)
  expect(projection.stores).toBe(false)
  expect(projection.catalog).toBe(false)
  expect(projection.transfers).toBe(false)
  expect(projection.dataImports).toBe(false)
  expect(projection.historicalTransfers).toBe(true)
  expect(projection.members).toBe(false)
})
