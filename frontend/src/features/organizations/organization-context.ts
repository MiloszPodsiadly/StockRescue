import { createContext, useContext } from 'react'
import type { Organization } from '@/api/organizations'
import type { components } from '@/api/schema'

export const OrganizationContext = createContext<Organization | null>(null)
export type OrganizationAccessState = {
  permissions: components['schemas']['PermissionsResponse'] | null
  loading: boolean
  error: unknown | null
}
export const OrganizationAccessContext = createContext<OrganizationAccessState | null>(null)

export function useOrganization() {
  const organization = useContext(OrganizationContext)
  if (!organization) throw new Error('Organization details require a current workspace')
  return organization
}

export function useOrganizationAccess() {
  const access = useContext(OrganizationAccessContext)
  if (!access) throw new Error('Organization permissions require a current workspace')
  return access
}
