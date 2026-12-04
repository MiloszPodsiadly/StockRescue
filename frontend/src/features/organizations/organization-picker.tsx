import { Button } from '@/components/ui/button'
import { useId } from 'react'
import type { Organization } from '@/api/organizations'
import { errorMessage } from '@/api/client'
import type { useOrganizationSelection } from './use-organization-selection'

export function OrganizationPicker({ selection, current, compact = false }: { selection: ReturnType<typeof useOrganizationSelection>, current?: Organization | null, compact?: boolean }) {
  const id = useId()
  const { memberships, offset, setOffset, switching, change } = selection
  const options = memberships.data?.items ?? []
  const selected = selection.selectionError || switching ? null : current ?? selection.active.data
  const firstItem = options.length ? offset + 1 : 0
  const lastItem = offset + options.length
  const organizationSelect = <select id={id} value={selected?.id ?? ''} disabled={switching || memberships.isFetching || memberships.isError} onChange={event => { if (event.target.value) void change(event.target.value) }} className="w-full min-w-0 rounded-xl border border-border bg-background px-3 py-3 text-base focus-visible:outline-2 focus-visible:outline-primary disabled:opacity-60"><option value="" disabled>{switching ? 'Switching organization…' : memberships.isError ? 'Organizations unavailable' : 'Choose an organization'}</option>{selected && !options.some(organization => organization.id === selected.id) && <option value={selected.id}>{selected.name}</option>}{options.map(organization => <option key={organization.id} value={organization.id}>{organization.name}</option>)}</select>
  const pagination = (offset > 0 || memberships.data?.hasMore) && <nav className="organization-pagination" aria-label="Organization pages">
    <span className="organization-pagination-label">Page {Math.floor(offset / 25) + 1}</span>
    <Button variant="outline" disabled={!offset || switching || memberships.isFetching} onClick={() => { setOffset(value => Math.max(0, value - 25)) }}>Previous organizations</Button>
    <Button variant="outline" disabled={!memberships.data?.hasMore || switching || memberships.isFetching} onClick={() => { setOffset(value => value + 25) }}>More organizations</Button>
  </nav>
  if (compact) return <section aria-label="Organization context" className="workspace-context-picker">
    <label htmlFor={id} className="workspace-context-label">Organization</label>
    <div className="workspace-context-controls">
      {organizationSelect}
      <Button variant="outline" disabled={switching || selection.active.isFetching || memberships.isFetching} onClick={selection.reload}>Reload</Button>
    </div>
    {options.length > 0 && <p className="organization-picker-help" aria-live="polite">Showing organizations {firstItem}–{lastItem}{memberships.data?.hasMore ? ' · more available' : ''}</p>}
    {pagination}
    {memberships.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(memberships.error)}</p>}
  </section>
  return <section aria-labelledby="organization-picker-heading" className="account-organization-picker">
    <div className="account-section-heading">
      <div>
        <p className="editorial-eyebrow"><span aria-hidden="true" />Existing access</p>
        <h2 id="organization-picker-heading">Choose an organization.</h2>
      </div>
      <p>Selecting an organization opens the membership already assigned to you. It does not create an organization or grant access.</p>
    </div>
    <div className="organization-picker-controls">
      <div className="organization-picker-field">
        <label htmlFor={id} className="text-sm font-medium">Organization</label>
        {organizationSelect}
      </div>
      <Button variant="outline" disabled={switching || selection.active.isFetching || memberships.isFetching} onClick={selection.reload}>Reload organizations</Button>
    </div>
    {options.length > 0 && <p className="organization-picker-help" aria-live="polite">Showing organizations {firstItem}–{lastItem}{memberships.data?.hasMore ? ' · more available' : ''}</p>}
    {pagination}
    {memberships.isError && <p role="alert" className="text-sm text-destructive">{errorMessage(memberships.error)}</p>}
  </section>
}
