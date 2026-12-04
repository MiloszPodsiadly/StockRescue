import type { Organization } from '@/api/organizations'
import type { components } from '@/api/schema'
import type { OrganizationAccessState } from './organization-context'

type Permissions = components['schemas']['PermissionsResponse']

export type WorkspaceAvailability = {
  permissions: Permissions | null
  operationsOverview: boolean
  catalog: boolean
  stores: boolean
  canReadAllStores: boolean
  canReadStores: boolean
  canCreateStore: boolean
  transfers: boolean
  dataImports: boolean
  historicalTransfers: boolean
  transportLanes: boolean
  members: boolean
  settings: boolean
  currentStore: { id: string, canReadStore: boolean, canReadInventory: boolean } | null
}

const unavailable: WorkspaceAvailability = {
  permissions: null,
  operationsOverview: false,
  catalog: false,
  stores: false,
  canReadAllStores: false,
  canReadStores: false,
  canCreateStore: false,
  transfers: false,
  dataImports: false,
  historicalTransfers: false,
  transportLanes: false,
  members: false,
  settings: false,
  currentStore: null,
}

export function projectWorkspaceAvailability(organization: Organization | null | undefined,
  access: OrganizationAccessState | null | undefined, currentStoreId?: string): WorkspaceAvailability {
  const permissions = access?.permissions
  const matches = Boolean(organization && permissions
    && organization.id === permissions.organization.id
    && organization.membershipId === permissions.organization.membershipId
    && organization.role === permissions.organization.role)
  if (!matches || access?.loading || access?.error
    || !permissions?.organizationActions.includes('READ_ORGANIZATION')) return unavailable

  const organizationActions = permissions.organizationActions
  const storeActions = permissions.allStoreActions
  const canReadAllStores = storeActions.includes('READ_STORE')
  const canReadStores = canReadAllStores || permissions.storeGrants.some(grant => grant.actions.includes('READ_STORE'))
  const canCreateStore = organizationActions.includes('CREATE_STORE')
  const canReadTransfers = storeActions.includes('READ_TRANSFERS')
    || permissions.storeGrants.some(grant => grant.actions.includes('READ_TRANSFERS'))
  const currentGrant = currentStoreId ? permissions.storeGrants.find(grant => grant.storeId === currentStoreId) : undefined

  return {
    permissions,
    operationsOverview: true,
    catalog: organizationActions.includes('READ_CATALOG'),
    stores: canReadStores || canCreateStore,
    canReadAllStores,
    canReadStores,
    canCreateStore,
    transfers: canReadTransfers,
    dataImports: organizationActions.includes('MANAGE_DATA_IMPORTS') || canReadStores,
    historicalTransfers: permissions.organization.role === 'ORG_ADMIN',
    transportLanes: organizationActions.includes('MANAGE_TRANSPORT_LANES'),
    members: organizationActions.includes('MANAGE_ACCESS'),
    settings: true,
    currentStore: currentStoreId ? {
      id: currentStoreId,
      canReadStore: canReadAllStores || Boolean(currentGrant?.actions.includes('READ_STORE')),
      canReadInventory: storeActions.includes('READ_INVENTORY') || Boolean(currentGrant?.actions.includes('READ_INVENTORY')),
    } : null,
  }
}
