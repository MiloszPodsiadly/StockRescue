import { useQuery } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import type { components } from '@/api/schema'
import { listStores } from '@/api/stores'
import { errorMessage } from '@/api/client'
import { AppLink } from '@/components/app-link'
import { StateMessage } from '@/components/state-message'
import { Button } from '@/components/ui/button'
import { OrganizationPage } from './organization-page'
import { useOrganization, useOrganizationAccess } from './organization-context'
import { useTenantKey } from './tenant-requests'

const STORE_PREVIEW_LIMIT = 4
type Permissions = components['schemas']['PermissionsResponse']
type StorePage = Awaited<ReturnType<typeof listStores>>
type OverviewAction = { title: string, description: string, href: string }

export function OperationsOverviewPage() {
  const { organizationId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId} showOrganizationHeading={false}>{organizationId && <OperationsOverview />}</OrganizationPage>
}

export function OperationsOverview() {
  const organization = useOrganization()
  const access = useOrganizationAccess()
  const queryKey = useTenantKey()
  const permissionMatches = access.permissions?.organization.id === organization.id
  const permissions = permissionMatches ? access.permissions : null
  const canReadAllStores = Boolean(permissions?.allStoreActions.includes('READ_STORE'))
  const canReadStores = canReadAllStores || Boolean(permissions?.storeGrants.some(grant => grant.actions.includes('READ_STORE')))
  const canCreateStore = Boolean(permissions?.organizationActions.includes('CREATE_STORE'))
  const storeAccessLabel = access.loading ? 'Checking permissions' : access.error || !permissions ? 'Access unavailable'
    : canReadAllStores ? 'All organization stores' : canReadStores ? 'Assigned stores' : canCreateStore ? 'Store setup' : 'No store read access'
  const storeQuery = useQuery({
    queryKey: [...queryKey, 'operations-overview', 'stores'],
    queryFn: ({ signal }) => listStores(organization.id, 'ALL', '', 0, signal, STORE_PREVIEW_LIMIT),
    enabled: Boolean(permissions && !access.loading && !access.error && canReadStores),
    refetchOnWindowFocus: true,
    staleTime: 15_000,
  })
  const canAccessImports = Boolean(permissions && (permissions.organizationActions.includes('MANAGE_DATA_IMPORTS')
    || permissions.allStoreActions.includes('READ_STORE')
    || permissions.storeGrants.some(grant => grant.actions.includes('READ_STORE'))))
  const canReadTransfers = Boolean(permissions && (permissions.allStoreActions.includes('READ_TRANSFERS')
    || permissions.storeGrants.some(grant => grant.actions.includes('READ_TRANSFERS'))))

  return <section className="operations-overview" aria-labelledby="operations-overview-heading">
    <header className="operations-overview-header">
      <div>
        <p className="editorial-eyebrow"><span aria-hidden="true" />Operations overview</p>
        <h1 id="operations-overview-heading">Operations overview</h1>
        <p>Make the next move clear with work available in your current organization access. Every view stays within the permissions the server returned.</p>
      </div>
      <dl className="operations-overview-scope" aria-label="Current workspace scope">
        <div><dt>Store access</dt><dd>{storeAccessLabel}</dd></div>
        <div><dt>Store context</dt><dd>No individual store selected</dd></div>
      </dl>
    </header>

    <div className="operations-overview-grid">
      <section className="operations-overview-panel operations-overview-stores" aria-labelledby="overview-stores-heading">
        <div className="operations-overview-panel-heading">
          <div>
            <p className="editorial-eyebrow"><span aria-hidden="true" />Store scope</p>
            <h3 id="overview-stores-heading">Stores in your workspace</h3>
          </div>
          {permissions && (canReadStores || canCreateStore) && <AppLink href={`/organizations/${organization.id}/stores`} className="operations-overview-text-link">Open stores</AppLink>}
        </div>

        {access.loading ? <StateMessage state="loading" title="Checking current access" description="Store summaries appear after the organization permissions are confirmed." />
          : access.error || !permissions ? <StateMessage state="unavailable" title="Access could not be confirmed" description={access.error ? errorMessage(access.error) : 'Reload the workspace to check your current organization access.'} />
            : !canReadStores ? <StateMessage state="forbidden" title="Store details are outside your current access" description="You can still use the organization modules listed alongside this overview. Ask an organization administrator to assign store access when you need store-level work." />
              : storeQuery.isPending ? <StateMessage state="loading" title="Loading stores" description="Reading one bounded page of store records in your current access scope." />
                : storeQuery.isError ? <div className="operations-overview-query-error"><StateMessage state="unavailable" title="Store summary unavailable" description={errorMessage(storeQuery.error)} /><Button variant="outline" disabled={storeQuery.isFetching} onClick={() => { void storeQuery.refetch() }}>Try again</Button></div>
                  : <StoreSnapshot page={storeQuery.data} organizationId={organization.id} canReadAllStores={canReadAllStores} canCreateStore={canCreateStore} refreshing={storeQuery.isFetching} onRefresh={() => { void storeQuery.refetch() }} />}
      </section>

      <section className="operations-overview-panel" aria-labelledby="overview-actions-heading">
        <p className="editorial-eyebrow"><span aria-hidden="true" />Available work</p>
        <h3 id="overview-actions-heading">Choose a useful next step</h3>
        {access.loading ? <StateMessage state="loading" title="Checking current access" description="Actions will appear when the current permissions are confirmed." />
          : access.error || !permissions ? <StateMessage state="unavailable" title="Actions are unavailable" description="Current permissions could not be confirmed. Reload the workspace before continuing." />
            : <ActionList organizationId={organization.id} permissions={permissions} canAccessImports={canAccessImports} canReadTransfers={canReadTransfers} canCreateStore={canCreateStore} canReadStores={canReadStores} />}
      </section>
    </div>
  </section>
}

function StoreSnapshot({ page, organizationId, canReadAllStores, canCreateStore, refreshing, onRefresh }: {
  page: StorePage
  organizationId: string
  canReadAllStores: boolean
  canCreateStore: boolean
  refreshing: boolean
  onRefresh: () => void
}) {
  const scope = canReadAllStores ? 'this organization' : 'your assigned store scope'
  const completeScope = canReadAllStores && !page.hasMore
  const stores = page.items
  const emptyDescription = canReadAllStores
    ? 'No store records are available in this organization yet.'
    : 'No store records are visible in your assigned scope. This does not describe stores outside your current access.'

  return <>
    <p className="operations-overview-store-summary">{page.hasMore
      ? `Showing ${stores.length} store records in ${scope}. More pages are available; this overview does not show an organization-wide total.`
      : `${stores.length} store ${stores.length === 1 ? 'record' : 'records'} in ${scope}.`}</p>
    {refreshing && <p role="status" className="operations-overview-refresh-status">Refreshing current store access…</p>}
    {stores.length === 0 ? <div className="operations-overview-empty">
      <StateMessage state="empty" title={completeScope ? 'No stores have been set up yet' : 'No stores in this access scope'} description={emptyDescription} />
      {completeScope && canCreateStore && <div className="operations-overview-setup">
        <p className="operations-overview-setup-label">First setup step</p>
        <p>Create a store, then review its storage zones and physical locations before recording stock.</p>
        <AppLink href={`/organizations/${organizationId}/stores`} className="operations-overview-primary-link">Create a store</AppLink>
      </div>}
    </div> : <ul className="operations-overview-store-list">
      {stores.map(store => {
        const canOpenStore = store.allowedActions.includes('READ_STORE')
        const canOpenInventory = store.active && store.allowedActions.includes('READ_INVENTORY')
        const canConfigureStore = store.allowedActions.includes('MANAGE_STORAGE_ZONES') || store.allowedActions.includes('MANAGE_STORAGE_LOCATIONS')
        const needsPhysicalSetup = store.active && store.importOnboarding && store.physicalConfigurationRequired
        return <li key={store.id}>
          <div className="operations-overview-store-details">
            <p className="operations-overview-store-code">{store.code}</p>
            <h4>{canOpenStore ? <AppLink href={`/organizations/${organizationId}/stores/${store.id}`}>{store.name}</AppLink> : store.name}</h4>
            <p>{[store.city, store.active ? 'Active' : 'Archived'].filter(Boolean).join(' · ')}</p>
            {needsPhysicalSetup && <p className="operations-overview-setup-needed">Physical setup is required before stock can be placed.</p>}
            {store.active && store.importOnboarding && !store.physicalConfigurationRequired && <p className="operations-overview-setup-note">A physical location is configured. Review storage compatibility before use.</p>}
            {needsPhysicalSetup && !canConfigureStore && <p className="operations-overview-setup-note">An authorized store manager must complete this setup.</p>}
          </div>
          <div className="operations-overview-store-actions">
            {needsPhysicalSetup && canConfigureStore && canOpenStore && <AppLink href={`/organizations/${organizationId}/stores/${store.id}`}>Review setup</AppLink>}
            {canOpenInventory && <AppLink href={`/organizations/${organizationId}/stores/${store.id}/inventory`}>Open inventory</AppLink>}
          </div>
        </li>
      })}
    </ul>}
    {page.hasMore && <p className="operations-overview-page-note">The store list is paginated. Open stores to review the next page; no total is inferred here.</p>}
    {canCreateStore && stores.length > 0 && <AppLink href={`/organizations/${organizationId}/stores`} className="operations-overview-text-link">Create or manage stores</AppLink>}
    <Button variant="outline" disabled={refreshing} onClick={onRefresh}>Refresh store summary</Button>
  </>
}

function ActionList({ organizationId, permissions, canAccessImports, canReadTransfers, canCreateStore, canReadStores }: {
  organizationId: string
  permissions: Permissions
  canAccessImports: boolean
  canReadTransfers: boolean
  canCreateStore: boolean
  canReadStores: boolean
}) {
  const actions: (OverviewAction | false)[] = [
    (canReadStores || canCreateStore) && { title: canCreateStore ? 'Set up or manage stores' : 'Review your stores', description: 'Open store records and the configuration available to your role.', href: `/organizations/${organizationId}/stores` },
    permissions.organizationActions.includes('READ_CATALOG') && { title: 'Review catalog and lot evidence', description: 'Open product records and their recorded source details.', href: `/organizations/${organizationId}/catalog` },
    canReadTransfers && { title: 'Review stock transfers', description: 'Check the current transfer records and actions available to your stores.', href: `/organizations/${organizationId}/transfers` },
    canAccessImports && { title: 'Review data imports', description: 'Open import runs available in your organization or store scope.', href: `/organizations/${organizationId}/data-imports` },
    permissions.organizationActions.includes('MANAGE_TRANSPORT_LANES') && { title: 'Review transport lanes', description: 'Inspect configured routes and their approved cost history.', href: `/organizations/${organizationId}/transport-lanes` },
    permissions.organizationActions.includes('MANAGE_ACCESS') && { title: 'Manage members and access', description: 'Review current membership and store assignments.', href: `/organizations/${organizationId}/members` },
  ]
  const availableActions = actions.filter((action): action is OverviewAction => action !== false)

  return availableActions.length ? <ul className="operations-overview-action-list">{availableActions.map(action => <li key={action.href}>
    <AppLink href={action.href} aria-label={action.title} aria-description={action.description}>
      <span>{action.title}</span><small>{action.description}</small>
    </AppLink>
  </li>)}</ul> : <StateMessage state="empty" title="No additional modules in this access" description="Your organization membership is confirmed, but no operational module actions are currently available." />
}
