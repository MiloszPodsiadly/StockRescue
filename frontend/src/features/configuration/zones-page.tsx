import { AppLink } from '@/components/app-link'
import { useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import { Button } from '@/components/ui/button'
import { StateMessage } from '@/components/state-message'
import { ApiError, errorMessage } from '@/api/client'
import { getStore } from '@/api/stores'
import { archiveZone, createZone, getZoneArchiveImpact, listZones, renameZone } from '@/api/configuration'
import type { Temperature, Zone, ZoneArchiveImpact } from '@/api/configuration'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantCommand } from '../organizations/use-tenant-command'
import { useTenantKey } from '../organizations/tenant-requests'
import { CommandError, panelClass } from './settings-fields'
import { Field, inputClass } from '@/components/form-field'
import { temperatureLabel } from './temperature-label'

export function ZonesPage() {
  const { organizationId, storeId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && storeId && <Zones key={storeId} organizationId={organizationId} storeId={storeId} />}</OrganizationPage>
}
function Zones({ organizationId, storeId }: { organizationId: string, storeId: string }) {
  const client = useQueryClient()
  const scope = useTenantKey()
  const [includeInactive, setIncludeInactive] = useState(false)
  const [offset, setOffset] = useState(0)
  const [notice, setNotice] = useState('')
  const store = useQuery({ queryKey: [...scope, 'store', storeId], queryFn: ({ signal }) => getStore(organizationId, storeId, signal), refetchInterval: 30000 })
  const zones = useQuery({ queryKey: [...scope, 'zones', storeId, includeInactive, offset], queryFn: ({ signal }) => listZones(organizationId, storeId, includeInactive, offset, signal), refetchInterval: 30000 })
  async function reload() { await client.invalidateQueries({ queryKey: [...scope, 'zones', storeId] }) }
  async function saved() { setNotice('Storage zone configuration saved.'); await reload() }
  if (store.isPending || zones.isPending) return <StateMessage state="loading" title="Loading storage zones" description="Checking this store's configuration and your access." />
  if (store.isError || zones.isError) return <div className="space-y-4"><StateMessage state="unavailable" title="Storage zones unavailable" description={errorMessage(store.error ?? zones.error)} /><Button onClick={() => { void store.refetch(); void zones.refetch() }}>Reload saved zones</Button></div>
  return <section className="store-configuration-page space-y-7">
    <header className="store-configuration-header"><div><AppLink href={`/organizations/${organizationId}/stores/${storeId}`} className="store-parent-link">{store.data.name}</AppLink><p className="editorial-eyebrow"><span aria-hidden="true" />Store setup</p><h2>Storage zones</h2><p>Temperature classes declare compatibility. They do not verify actual temperature, available space or transport capacity. A zone's class stays fixed; deactivation is permanent.</p></div><dl className="store-context-facts"><div><dt>Store timezone</dt><dd>{store.data.zoneId}</dd></div><div><dt>Store status</dt><dd>{store.data.active ? 'Active' : 'Archived'}</dd></div></dl></header>
    {notice && <p role="status">{notice}</p>}
    <div className="flex flex-wrap items-center gap-4"><label className="flex gap-2 text-sm"><input type="checkbox" checked={includeInactive} onChange={event => { setIncludeInactive(event.target.checked); setOffset(0) }} />Include inactive zones</label><Button variant="outline" disabled={zones.isFetching} onClick={() => { void reload() }}>Reload saved zones</Button></div>
    {zones.isFetching && <StateMessage state="loading" title="Refreshing zones" description="Checking saved values." />}
    <div hidden={zones.isFetching} className="space-y-7">
      {zones.data.canManage && <NewZone organizationId={organizationId} storeId={storeId} onSaved={saved} />}
      {!zones.data.items.length && <StateMessage state="empty" title="No storage zones" description="This store has no zones matching the current filter. Compatibility is unconfigured." />}
      <div className="store-zone-list">{zones.data.items.map(zone => <ZoneCard key={`${zone.id}:${zone.version}`} zone={zone} canManage={zones.data.canManage} organizationId={organizationId} storeId={storeId} onSaved={saved} />)}</div>
      <nav aria-label="Storage zone pages" className="store-zone-pagination"><span>Page {Math.floor(offset / 100) + 1}</span><Button variant="outline" disabled={!offset || zones.isFetching} onClick={() => { setOffset(value => Math.max(0, value - 100)) }}>Previous zones</Button><Button variant="outline" disabled={!zones.data.hasMore || zones.isFetching} onClick={() => { setOffset(value => value + 100) }}>Next zones</Button></nav>
    </div>
  </section>
}
function NewZone({ organizationId, storeId, onSaved }: { organizationId: string, storeId: string, onSaved: () => Promise<void> }) {
  const [name, setName] = useState('')
  const [temperature, setTemperature] = useState<Temperature>('AMBIENT')
  const command = useTenantCommand(async () => { setName(''); await onSaved() })
  return <form className={panelClass} onSubmit={event => { event.preventDefault(); if (!command.isPending) command.mutate(signal => createZone(organizationId, storeId, name, temperature, signal)) }}>
    <h3 className="text-xl font-semibold">Create a storage zone</h3>
    <Field label="Zone name">{id => <input id={id} required maxLength={100} value={name} disabled={command.isPending} onChange={event => { setName(event.target.value) }} className={inputClass} />}</Field>
    <Field label="Temperature class">{id => <select id={id} value={temperature} disabled={command.isPending} onChange={event => { setTemperature(event.target.value as Temperature) }} className={inputClass}>{(['AMBIENT', 'CHILLED', 'FROZEN'] as const).map(value => <option key={value} value={value}>{temperatureLabel(value)}</option>)}</select>}</Field>
    {command.isError && <CommandError error={command.error} />}
    <Button type="submit" disabled={command.isPending}>{command.isPending ? 'Saving zone…' : 'Create zone'}</Button>
  </form>
}
function ZoneCard({ zone, canManage, organizationId, storeId, onSaved }: { zone: Zone, canManage: boolean, organizationId: string, storeId: string, onSaved: () => Promise<void> }) {
  const [editing, setEditing] = useState(false)
  const [name, setName] = useState(zone.name)
  const [reason, setReason] = useState('')
  const [archiveReason, setArchiveReason] = useState('')
  const [impact, setImpact] = useState<ZoneArchiveImpact | null>(null)
  const [confirmed, setConfirmed] = useState(false)
  const command = useTenantCommand(onSaved)
  const scope = useTenantKey()
  const impactQuery = useQuery({
    queryKey: [...scope, 'zone-archive-impact', storeId, zone.id, zone.version],
    queryFn: ({ signal }) => getZoneArchiveImpact(organizationId, storeId, zone, signal),
    enabled: false, retry: false, staleTime: 0, gcTime: 0,
  })
  async function reviewImpact() {
    setImpact(null)
    setConfirmed(false)
    const result = await impactQuery.refetch()
    if (result.isSuccess) setImpact(result.data)
  }
  function submitArchive(signal: AbortSignal) {
    if (!impact) return Promise.resolve()
    return archiveZone(organizationId, storeId, zone, archiveReason, impact, signal).catch(error => {
      if (error instanceof ApiError && (error.code === 'ZONE_IMPACT_CHANGED' || error.code === 'ZONE_HAS_ACTIVE_LOCATIONS')) {
        setImpact(null)
        setConfirmed(false)
        void reviewImpact()
      }
      throw error
    })
  }
  const hasDependencies = impact !== null && impact.activeLaneCount + impact.inactiveLaneCount + impact.futureScheduledRevisionCount > 0
  return <article className={panelClass + ' storage-zone-card'}>
    <header className="storage-zone-card-header"><div><h3 className="break-words text-xl font-semibold">{zone.name}</h3><p>Declared compatibility: <strong>{temperatureLabel(zone.temperatureClass)}</strong></p></div><span className={zone.active ? 'store-status store-status--active' : 'store-status store-status--archived'}>{zone.active ? 'Active' : 'Inactive'}</span></header>
    <p className="storage-zone-version">Zone version {zone.version}</p>
    {!zone.active && <p className="storage-zone-retained">Inactive zone history is retained. Deactivation cannot be undone.</p>}
    {canManage && zone.active && <Button variant="outline" onClick={() => { setEditing(value => !value); setImpact(null); setConfirmed(false) }} disabled={command.isPending}>Edit {zone.name}</Button>}
    {editing && <form className="space-y-5" onSubmit={event => { event.preventDefault(); if (!command.isPending) command.mutate(signal => renameZone(organizationId, storeId, zone, name, reason, signal)) }}>
      <Field label="Updated zone name">{id => <input id={id} required maxLength={100} value={name} disabled={command.isPending} onChange={event => { setName(event.target.value) }} className={inputClass} />}</Field>
      <Field label="Reason for zone change">{id => <textarea id={id} required maxLength={500} value={reason} disabled={command.isPending} onChange={event => { setReason(event.target.value) }} className={inputClass} />}</Field>
      <Button type="submit" disabled={command.isPending}>Save zone name</Button>
    </form>}
    {command.isError && <CommandError error={command.error} />}
    {editing && <section aria-label="Permanent zone deactivation" className="space-y-5 rounded-xl border border-destructive/30 p-5">
      <div><h4 className="text-lg font-semibold">Permanent zone deactivation</h4><p className="mt-2 text-sm text-muted-foreground">Deactivation cannot be undone and does not delete the zone record. Review affected routes, scheduled costs and active locations before confirming.</p></div>
      <Field label="Reason for deactivation">{id => <textarea id={id} required maxLength={500} value={archiveReason} disabled={command.isPending} onChange={event => { setArchiveReason(event.target.value) }} className={inputClass} />}</Field>
      {impactQuery.isError && !impact && <CommandError error={impactQuery.error} />}
      {impact && <div role="region" aria-label="Zone archive impact" className="space-y-3 rounded-xl bg-muted p-4">
        <p className="font-medium">Impact preview as of {new Date(impact.asOf).toLocaleString()}.</p>
        <dl className="grid grid-cols-1 gap-3 text-sm sm:grid-cols-3">
          <div><dt className="text-muted-foreground">Active lanes affected</dt><dd className="font-semibold">{impact.activeLaneCount}</dd></div>
          <div><dt className="text-muted-foreground">Inactive lanes affected</dt><dd className="font-semibold">{impact.inactiveLaneCount}</dd></div>
          <div><dt className="text-muted-foreground">Future scheduled revisions</dt><dd className="font-semibold">{impact.futureScheduledRevisionCount}</dd></div>
          <div><dt className="text-muted-foreground">Active storage locations</dt><dd className="font-semibold">{impact.activeLocationCount}</dd></div>
        </dl>
        {hasDependencies
          ? <p className="text-sm">Affected lanes become unavailable. Future revisions remain in history and are not cancelled automatically.</p>
          : <p className="text-sm">No lanes or future scheduled revisions currently depend on this zone.</p>}
        {impact.activeLocationCount > 0 && <p role="alert" className="text-sm">Archive active storage locations before deactivating this zone.</p>}
      </div>}
      <Button type="button" variant="outline" disabled={impactQuery.isFetching || command.isPending} onClick={() => { void reviewImpact() }}>
        {impactQuery.isFetching ? 'Refreshing impact…' : impact ? 'Refresh impact preview' : 'Review impact before deactivation'}
      </Button>
      {impact && <>
        <label className="flex items-start gap-3 text-sm"><input type="checkbox" checked={confirmed} disabled={command.isPending} onChange={event => { setConfirmed(event.target.checked) }} />I reviewed this impact and confirm permanent deactivation.</label>
        <div className="flex flex-wrap gap-3">
          <Button type="button" variant="outline" disabled={!confirmed || !archiveReason.trim() || impact.activeLocationCount > 0 || command.isPending} onClick={() => { command.mutate(submitArchive) }}>
            {command.isPending ? 'Deactivating zone…' : 'Confirm zone deactivation'}
          </Button>
          <Button type="button" variant="outline" disabled={command.isPending} onClick={() => { setImpact(null); setConfirmed(false); setArchiveReason('') }}>Cancel deactivation review</Button>
        </div>
      </>}
    </section>}
  </article>
}
