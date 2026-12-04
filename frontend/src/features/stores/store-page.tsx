import { AppLink } from '@/components/app-link'
import { useLayoutEffect, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import { Button } from '@/components/ui/button'
import { StateMessage } from '@/components/state-message'
import { errorMessage } from '@/api/client'
import { archiveStore, getStore } from '@/api/stores'
import type { Store } from '@/api/stores'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantKey, useTenantRequests } from '../organizations/tenant-requests'
import { StoreForm } from './store-form'

export function StorePage() {
  const { organizationId, storeId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && storeId && <StoreDetail key={storeId} organizationId={organizationId} storeId={storeId} />}</OrganizationPage>
}
function StoreDetail({ organizationId, storeId }: { organizationId: string, storeId: string }) {
  const client = useQueryClient()
  const scope = useTenantKey()
  const [editing, setEditing] = useState(false)
  const [deactivating, setDeactivating] = useState(false)
  const [reason, setReason] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const tenantSignal = useTenantRequests()
  const request = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => { request.current?.abort() }, [])
  const key = [...scope, 'store', storeId] as const
  const store = useQuery({ queryKey: key, queryFn: ({ signal }) => getStore(organizationId, storeId, signal), refetchOnWindowFocus: true, refetchInterval: 30000 })
  async function saved(result: Store) {
    setEditing(false); setDeactivating(false); setReason(''); setConfirmed(false)
    client.setQueryData(key, result)
    await client.invalidateQueries({ queryKey: [...scope, 'stores'] })
  }
  const archive = useMutation({ mutationKey: [...key, 'archive'], retry: false, gcTime: 0, mutationFn: async () => {
    if (!store.data || !confirmed) throw new Error('Confirm store deactivation')
    const controller = new AbortController(); request.current = controller
    return archiveStore(organizationId, store.data, reason, AbortSignal.any([tenantSignal(), controller.signal]))
  }, onSuccess: saved })
  if (store.isPending) return <StateMessage state="loading" title="Loading store" description="Checking your current store access." />
  if (store.isError) return <div className="space-y-4"><StateMessage state="unavailable" title="Store unavailable" description={errorMessage(store.error)} /><Button onClick={() => { void store.refetch() }}>Check store access again</Button></div>
  const current = store.data
  const storePath = '/organizations/' + organizationId + '/stores/' + storeId
  return <section className="store-detail space-y-7">
    <header className="store-detail-header">
      <AppLink href={'/organizations/' + organizationId + '/stores'} className="store-back-link">Back to stores</AppLink>
      <div className="store-detail-title-row"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Store record</p><p className="store-code">{current.code}</p><h2>{current.name}</h2></div><span className={current.active ? 'store-status store-status--active' : 'store-status store-status--archived'}>{current.active ? 'Active' : 'Archived'}</span></div>
      <dl className="store-timezone-fact"><div><dt>IANA timezone</dt><dd>{current.zoneId}</dd></div></dl>
    </header>
    <div className="store-detail-toolbar"><p>Review this store's setup and available operations.</p><Button variant="outline" disabled={store.isFetching || archive.isPending} onClick={() => { setEditing(false); setDeactivating(false); void store.refetch() }}>Reload saved store</Button></div>
    <section className="store-tools-panel" aria-labelledby="store-tools-heading">
      <header><div><p className="editorial-eyebrow"><span aria-hidden="true" />Store access</p><h3 id="store-tools-heading">Store tools</h3></div><p>Open configuration and inventory available to your current store access.</p></header>
      <nav aria-label="Store tools"><ul className="store-tools-grid">
        <li><AppLink href={storePath + '/storage-zones'} aria-label="Storage zones" aria-describedby="store-zones-description"><span>Storage zones</span><span className="store-tool-action" aria-hidden="true">Open</span><p id="store-zones-description">Review declared temperature compatibility and zone history.</p></AppLink></li>
        <li><AppLink href={storePath + '/storage-locations'} aria-label="Storage locations" aria-describedby="store-locations-description"><span>Storage locations</span><span className="store-tool-action" aria-hidden="true">Open</span><p id="store-locations-description">Review location codes and their assigned storage zones.</p></AppLink></li>
        {current.allowedActions.includes('READ_INVENTORY') && <li><AppLink href={storePath + '/inventory'} aria-label="Inventory" aria-describedby="store-inventory-description"><span>Inventory</span><span className="store-tool-action" aria-hidden="true">Open</span><p id="store-inventory-description">Review recorded inventory for this store.</p></AppLink></li>}
      </ul></nav>
    </section>
    {current.importOnboarding && <aside className="store-import-note" aria-label="Import store setup"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Imported configuration</p><h3>Physical setup review</h3><p>{current.physicalConfigurationRequired ? 'Configure a storage zone and physical location before placing stock. Importing the store did not create physical storage or confirm safe conditions.' : 'A physical location is configured. Review its storage zone and product compatibility before use.'}</p></div><div className="store-import-links"><AppLink href={storePath + '/storage-zones'}>Review storage zones</AppLink><AppLink href={storePath + '/storage-locations'}>Configure locations</AppLink></div></aside>}
    {store.isFetching ? <StateMessage state="loading" title="Refreshing store" description="Confirming current data and permissions." /> : <section className="store-address-panel" aria-labelledby="store-address-heading"><header><div><p className="editorial-eyebrow"><span aria-hidden="true" />Store details</p><h3 id="store-address-heading">Recorded address</h3></div></header><dl className="store-address-grid">{[['Address line', current.addressLine1], ['City', current.city], ['Postal code', current.postalCode], ['Country code', current.countryCode]].map(([label, value]) => <div key={label}><dt>{label}</dt><dd>{value || 'Not provided'}</dd></div>)}</dl><div className="store-management-actions">{current.allowedActions.includes('EDIT_STORE') && <Button disabled={archive.isPending} onClick={() => { setEditing(value => !value); setDeactivating(false) }}>Edit store</Button>}{current.allowedActions.includes('ARCHIVE_STORE') && <Button variant="outline" disabled={archive.isPending} onClick={() => { setDeactivating(value => !value); setEditing(false); archive.reset() }}>Deactivate store</Button>}</div></section>}
    {editing && current.allowedActions.includes('EDIT_STORE') && <div hidden={store.isFetching}><StoreForm key={current.version} organizationId={organizationId} store={current} onSaved={saved} /></div>}
    {archive.isError && <p role="alert" className="rounded-xl border border-destructive/30 p-4 text-sm text-destructive">{errorMessage(archive.error)} Reload the saved store before retrying an uncertain result.</p>}
    {deactivating && current.allowedActions.includes('ARCHIVE_STORE') && <form onSubmit={event => { event.preventDefault(); if (confirmed && !archive.isPending) archive.mutate() }} className="store-deactivation-form"><header><p className="editorial-eyebrow"><span aria-hidden="true" />Retained record</p><h3>Confirm store deactivation</h3><p>Deactivation closes the store to new operations and cannot be undone. Complete or reconcile open transfers first. The store code and records remain available for authorized review; this action does not delete the store.</p></header><label>Reason for deactivation<textarea required maxLength={500} value={reason} disabled={archive.isPending} onChange={event => { setReason(event.target.value) }} className="mt-2 w-full rounded-xl border border-border bg-background px-4 py-3 text-base" /></label><label className="store-deactivation-confirm"><input type="checkbox" required checked={confirmed} disabled={archive.isPending} onChange={event => { setConfirmed(event.target.checked) }} />I confirm this store should be deactivated.</label><Button type="submit" disabled={!confirmed || archive.isPending}>{archive.isPending ? 'Deactivating store…' : 'Confirm deactivation'}</Button></form>}
  </section>
}
