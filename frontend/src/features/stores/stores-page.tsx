import { AppLink } from '@/components/app-link'
import { Field, inputClass } from '@/components/form-field'
import { StateMessage } from '@/components/state-message'
import { Button } from '@/components/ui/button'
import { errorMessage } from '@/api/client'
import { listStores } from '@/api/stores'
import type { StoreState } from '@/api/stores'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import { useState } from 'react'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantKey } from '../organizations/tenant-requests'
import { StoreForm } from './store-form'

export function StoresPage() {
  const { organizationId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && <StoreList organizationId={organizationId} />}</OrganizationPage>
}

function StoreList({ organizationId }: { organizationId: string }) {
  const client = useQueryClient()
  const [offset, setOffset] = useState(0)
  const [state, setState] = useState<StoreState>('ACTIVE')
  const [draft, setDraft] = useState('')
  const [search, setSearch] = useState('')
  const key = [...useTenantKey(), 'stores'] as const
  const stores = useQuery({ queryKey: [...key, state, search, offset], queryFn: ({ signal }) => listStores(organizationId, state, search, offset, signal), refetchOnWindowFocus: true, refetchInterval: 30000 })
  if (stores.isPending) return <StateMessage state="loading" title="Loading stores" description="Checking current store access." />
  if (stores.isError) return <div className="space-y-4"><StateMessage state="unavailable" title="Stores unavailable" description={errorMessage(stores.error)} /><Button onClick={() => { void stores.refetch() }}>Check store access again</Button></div>

  const pageNumber = Math.floor(offset / 25) + 1
  return <section aria-labelledby="stores-heading" className="store-directory space-y-7">
    <header className="store-directory-header">
      <div><p className="editorial-eyebrow"><span aria-hidden="true" />Store network</p><h2 id="stores-heading">Stores</h2><p>Browse each store's identity, timezone and recorded address for this organization.</p></div>
      <p className="store-directory-note">Store codes remain fixed after creation. Store records can be deactivated and retained for authorized review.</p>
    </header>

    <form className="catalog-filter-panel store-filter-panel" onSubmit={event => { event.preventDefault(); setSearch(draft.trim()); setOffset(0) }}>
      <Field label="Search stores">{id => <input id={id} maxLength={100} value={draft} onChange={event => { setDraft(event.target.value) }} className={inputClass} />}</Field>
      <Field label="Store state">{id => <select id={id} value={state} onChange={event => { setState(event.target.value as StoreState); setOffset(0) }} className={inputClass}><option value="ACTIVE">Active stores</option><option value="ARCHIVED">Archived stores</option><option value="ALL">All states</option></select>}</Field>
      <Button type="submit">Search</Button>
    </form>

    <div className="store-directory-toolbar">
      <p role="status">Page {pageNumber}. {stores.data.items.length} {stores.data.items.length === 1 ? 'store' : 'stores'} shown.</p>
      <Button variant="outline" disabled={stores.isFetching} onClick={() => { void stores.refetch() }}>Reload stores</Button>
    </div>

    {stores.isFetching ? <StateMessage state="loading" title="Refreshing stores" description="Checking current values and access." /> : stores.data.items.length === 0
      ? <StateMessage state="empty" title="No stores in this view" description="Change the search or state filter. Organization administrators can create stores below; staff see stores assigned to their access." />
      : <ul className="store-directory-grid">{stores.data.items.map(store => {
        const address = [store.addressLine1, [store.postalCode, store.city].filter(Boolean).join(' '), store.countryCode].filter(Boolean)
        return <li key={store.id} className="store-directory-card">
          <header><p className="store-code">{store.code}</p><span className={store.active ? 'store-status store-status--active' : 'store-status store-status--archived'}>{store.active ? 'Active' : 'Archived'}</span></header>
          <h3><AppLink href={'/organizations/' + organizationId + '/stores/' + store.id}>{store.name}</AppLink></h3>
          <dl className="store-card-facts"><div><dt>IANA timezone</dt><dd>{store.zoneId}</dd></div><div><dt>Recorded address</dt><dd>{address.length ? address.join(', ') : 'Not provided'}</dd></div></dl>
          {store.importOnboarding && <p className="store-onboarding-note"><strong>Imported store setup</strong>{store.physicalConfigurationRequired ? ' A storage zone and physical location must be configured before placing stock.' : ' A physical location is recorded; review its zone and product compatibility before use.'}</p>}
        </li>
      })}</ul>}

    {(offset > 0 || stores.data.hasMore) && <nav aria-label="Store pages" className="store-directory-pagination"><Button variant="outline" disabled={!offset || stores.isFetching} onClick={() => { setOffset(value => Math.max(0, value - 25)) }}>Previous stores</Button><span>Page {pageNumber}</span><Button variant="outline" disabled={!stores.data.hasMore || stores.isFetching} onClick={() => { setOffset(value => value + 25) }}>More stores</Button></nav>}
    {stores.data.canCreate && <div hidden={stores.isFetching}><StoreForm organizationId={organizationId} onSaved={async () => { await client.invalidateQueries({ queryKey: key }) }} /></div>}
  </section>
}
