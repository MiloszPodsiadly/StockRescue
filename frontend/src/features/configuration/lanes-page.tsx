import { AppLink } from '@/components/app-link'
import { useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import { Button } from '@/components/ui/button'
import { StateMessage } from '@/components/state-message'
import { ApiError, errorMessage } from '@/api/client'
import { createLane, listLanes, lookupLane } from '@/api/configuration'
import type { Lane, LaneCreation, LaneUpdate, Revision } from '@/api/configuration'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantCommand } from '../organizations/use-tenant-command'
import { useTenantKey } from '../organizations/tenant-requests'
import { CostRevisionForm, LaneSetupForm } from './lane-forms'
import { CommandError, panelClass } from './settings-fields'
import { ScheduleCancellationReview } from './scheduled-cost-review'
import { isAfterInstant } from './scheduled-cost-history'
import { useLaneControl } from './use-lane-control'

export function LanesPage() {
  const { organizationId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && <Lanes key={organizationId} organizationId={organizationId} />}</OrganizationPage>
}

type LaneCreationOutcome =
  | { kind: 'created', lane: Lane }
  | { kind: 'recovered', lane: Lane, zonesMatch: boolean }
  | { kind: 'unconfirmed', request: LaneCreation, message: string }

function Lanes({ organizationId }: { organizationId: string }) {
  const client = useQueryClient()
  const scope = useTenantKey()
  const [offset, setOffset] = useState(0)
  const [creationOutcome, setCreationOutcome] = useState<LaneCreationOutcome | null>(null)
  const commandLock = useRef(false)
  const refreshLaneList = useRef(false)
  const lanes = useQuery({ queryKey: [...scope, 'lanes', offset], queryFn: ({ signal }) => listLanes(organizationId, offset, signal), refetchInterval: 30000 })
  const command = useTenantCommand(async () => {
    if (refreshLaneList.current) await client.invalidateQueries({ queryKey: [...scope, 'lanes'] })
  })
  async function reconcileCreation(request: LaneCreation, signal: AbortSignal) {
    try {
      const lookup = await lookupLane(organizationId, request.originStoreId, request.destinationStoreId, signal)
      signal.throwIfAborted()
      if (!lookup.lane) {
        setCreationOutcome({ kind: 'unconfirmed', request, message: 'No saved lane is visible yet. The earlier request may still be completing; check again before submitting another creation request.' })
        return
      }
      refreshLaneList.current = true
      setCreationOutcome({ kind: 'recovered', lane: lookup.lane, zonesMatch: lookup.lane.originZoneId === request.originZoneId && lookup.lane.destinationZoneId === request.destinationZoneId })
    } catch (error) {
      if (signal.aborted) throw error
      if (error instanceof ApiError && [401, 403, 404].includes(error.status)) {
        setCreationOutcome({ kind: 'unconfirmed', request, message: 'Access is unavailable. Restore access and check for the saved lane before submitting another creation request.' })
        throw error
      }
      setCreationOutcome({ kind: 'unconfirmed', request, message: 'We could not check whether the lane was saved. Check again before submitting another creation request.' })
    }
  }
  function runCreationCommand(action: (signal: AbortSignal) => Promise<void>) {
    if (commandLock.current) return
    commandLock.current = true
    refreshLaneList.current = false
    command.reset()
    command.mutate(action, { onSettled: () => { commandLock.current = false } })
  }
  function submitLane(body: LaneCreation | LaneUpdate) {
    if ('version' in body || commandLock.current) return
    setCreationOutcome(null)
    runCreationCommand(async signal => {
      try {
        const saved = await createLane(organizationId, body, signal)
        signal.throwIfAborted()
        refreshLaneList.current = true
        setCreationOutcome({ kind: 'created', lane: saved })
      } catch (error) {
        if (!isAmbiguousCreateFailure(error)) throw error
        if (signal.aborted) {
          setCreationOutcome({ kind: 'unconfirmed', request: body, message: 'The request was interrupted. Confirm the saved lane before submitting another creation request.' })
          return
        }
        await reconcileCreation(body, signal)
      }
    })
  }
  function recheckCreation() {
    const pending = creationOutcome
    if (pending?.kind !== 'unconfirmed' || commandLock.current) return
    runCreationCommand(signal => reconcileCreation(pending.request, signal))
  }
  if (lanes.isPending) return <StateMessage state="loading" title="Loading transport lanes" description="Checking organization configuration and your access." />
  if (lanes.isError) return <section className="space-y-4"><StateMessage state="unavailable" title="Transport lanes unavailable" description={errorMessage(lanes.error)} /><Button disabled={lanes.isFetching} onClick={() => { command.reset(); void lanes.refetch() }}>Reload saved lanes</Button>{command.isError && <CommandError error={command.error} />}{creationOutcome && <LaneCreationFeedback organizationId={organizationId} outcome={creationOutcome} busy={command.isPending} onRecheck={recheckCreation} />}</section>
  const creationNeedsReview = creationOutcome?.kind === 'recovered' || creationOutcome?.kind === 'unconfirmed'
  return <section className="space-y-7">
    <header className="rounded-3xl border border-border bg-card p-5 shadow-sm sm:p-7">
      <p className="text-xs font-semibold uppercase tracking-[0.16em] text-primary">Organization configuration</p>
      <div className="mt-2 flex flex-wrap items-end justify-between gap-4"><div><h2 className="text-3xl font-semibold">Transport lanes</h2><p className="mt-3 max-w-3xl text-sm text-muted-foreground">Directed routes between this organization's stores. An absent route or cost is unconfigured. These settings do not establish available vehicles, space or permission to ship goods.</p></div><Button variant="outline" disabled={lanes.isFetching || command.isPending} onClick={() => { command.reset(); void lanes.refetch() }}>{lanes.isFetching ? 'Refreshing lanes…' : 'Reload saved lanes'}</Button></div>
    </header>
    {command.isError && <CommandError error={command.error} />}
    {creationOutcome && <LaneCreationFeedback organizationId={organizationId} outcome={creationOutcome} busy={command.isPending} onRecheck={recheckCreation} />}
    {lanes.isFetching && <StateMessage state="loading" title="Refreshing transport lanes" description="Checking saved configuration." />}
    <div hidden={lanes.isFetching} className="space-y-7">
      {!creationNeedsReview && <LaneSetupForm key={creationOutcome?.kind === 'created' ? creationOutcome.lane.id : 'new'} organizationId={organizationId} saving={command.isPending} onSubmit={submitLane} />}
      {!lanes.data.items.length && <StateMessage state="empty" title="No transport lanes" description="Routes, costs and journey durations are unconfigured." />}
      <section aria-label="Lane directory" className="space-y-4">
        {lanes.data.items.length > 0 && <div className="flex flex-wrap items-end justify-between gap-2"><div><h3 className="text-xl font-semibold">Configured routes</h3><p className="mt-1 text-sm text-muted-foreground">Current cost and duration reflect the server's effective revision.</p></div><p className="text-sm text-muted-foreground">{lanes.data.items.length} shown on this page</p></div>}
        <div className="grid gap-4 xl:grid-cols-2">{lanes.data.items.map(lane => <LaneDirectoryEntry key={lane.id} organizationId={organizationId} lane={lane} />)}</div>
      </section>
      <div className="flex gap-3"><Button variant="outline" disabled={!offset} onClick={() => { setOffset(value => Math.max(0, value - 25)) }}>Previous lanes</Button><Button variant="outline" disabled={!lanes.data.hasMore} onClick={() => { setOffset(value => value + 25) }}>Next lanes</Button></div>
    </div>
  </section>
}

function LaneCreationFeedback({ organizationId, outcome, busy, onRecheck }: { organizationId: string, outcome: LaneCreationOutcome, busy: boolean, onRecheck: () => void }) {
  if (outcome.kind === 'created') return <div className="space-y-2"><p role="status">Transport lane saved. Add a cost revision to finish its configuration.</p><AppLink className="inline-flex text-primary underline" href={`/organizations/${organizationId}/transport-lanes/${outcome.lane.id}`}>Open saved lane</AppLink></div>
  if (outcome.kind === 'recovered') return <div className="space-y-2"><p role="status">An existing lane was found after the creation result became uncertain. The lookup cannot establish who created it; review the saved lane and its history before continuing.</p>{!outcome.zonesMatch && <p role="alert">The saved origin or destination zone differs from the requested configuration. Review the existing lane manually before making changes.</p>}<AppLink className="inline-flex text-primary underline" href={`/organizations/${organizationId}/transport-lanes/${outcome.lane.id}`}>Open existing lane</AppLink></div>
  return <div className="space-y-3"><p role="status">Lane creation result is unconfirmed. {outcome.message}</p><Button disabled={busy} onClick={onRecheck}>{busy ? 'Checking saved lane…' : 'Check for saved lane'}</Button></div>
}

function isAmbiguousCreateFailure(error: unknown) {
  if (error instanceof ApiError) return error.status === 408 || error.status === 425 || error.status >= 500
  return error instanceof TypeError || error instanceof Error && (error.name === 'AbortError' || error.name === 'TimeoutError')
}

const missingLabels: Record<Lane['missing'][number], string> = {
  NO_LANE: 'No route is configured.', INACTIVE_LANE: 'This lane is inactive.', INACTIVE_STORE: 'A store is inactive.', MISSING_ZONES: 'Storage zones are missing.', INACTIVE_ZONE: 'A selected zone is inactive.', INCOMPATIBLE_ZONES: 'The selected zones have incompatible temperature classes.', NO_EFFECTIVE_COST: 'No cost revision is effective yet. Cost and duration are unavailable.', COST_ZONE_MISMATCH: 'The current zones differ from the cost evidence. Approve a new cost revision.',
}

function laneStatusClasses(status: Lane['status']) {
  if (status === 'CONFIGURED') return 'border-emerald-600/30 bg-emerald-600/10 text-emerald-800 dark:text-emerald-200'
  if (status === 'INACTIVE') return 'border-border bg-muted text-muted-foreground'
  return 'border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200'
}

function LaneDirectoryEntry({ organizationId, lane }: { organizationId: string, lane: Lane }) {
  const zoneIssues = lane.missing.some(value => ['MISSING_ZONES', 'INACTIVE_ZONE', 'INCOMPATIBLE_ZONES', 'COST_ZONE_MISMATCH'].includes(value))
  const zoneSummary = lane.status === 'CONFIGURED' ? 'Compatible under current configuration'
    : zoneIssues ? 'Zone review required' : lane.originZoneId && lane.destinationZoneId ? 'No zone blocker reported' : 'Zones not configured'
  return <article aria-label={`Lane ${lane.originStoreName} to ${lane.destinationStoreName}`} className="min-w-0 rounded-3xl border border-border bg-card p-5 shadow-sm transition-shadow hover:shadow-md sm:p-6">
    <header className="flex flex-wrap items-start justify-between gap-3">
      <div className="min-w-0">
        <p className="text-xs font-semibold uppercase tracking-[0.14em] text-muted-foreground">Directed lane</p>
        <h4 className="mt-1 break-words text-xl font-semibold"><AppLink className="text-primary underline underline-offset-4" href={`/organizations/${organizationId}/transport-lanes/${lane.id}`}>{lane.originStoreName} → {lane.destinationStoreName}</AppLink></h4>
      </div>
      <span aria-label={`Configuration status: ${lane.status}`} className={`rounded-full border px-3 py-1 text-sm font-semibold ${laneStatusClasses(lane.status)}`}>{lane.status}</span>
    </header>
    <dl className="mt-5 grid gap-3 sm:grid-cols-3">
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Current effective cost</dt><dd className="mt-2 break-words text-lg font-semibold numeric-data">{lane.currentCost ? `${lane.currentCost.costAmount} ${lane.currentCost.currencyCode}` : 'Unavailable'}</dd></div>
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Current journey duration</dt><dd className="mt-2 text-lg font-semibold numeric-data">{lane.currentCost ? `${lane.currentCost.durationMinutes} minutes` : 'Unavailable'}</dd></div>
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Storage zone status</dt><dd className="mt-2 text-sm font-medium">{zoneSummary}</dd></div>
    </dl>
    {lane.missing.length > 0 && <ul aria-label="Configuration findings" className="mt-4 grid gap-2 sm:grid-cols-2">{lane.missing.map(value => <li key={value} className="rounded-xl border border-amber-500/30 bg-amber-500/5 p-3 text-sm">{missingLabels[value]}</li>)}</ul>}
    <div className="mt-4 flex flex-wrap items-center justify-between gap-3 border-t border-border pt-4 text-xs text-muted-foreground">
      <span>Checked at <time dateTime={lane.asOf}>{lane.asOf}</time> · latest approved revision {lane.latestRevision}</span>
      <AppLink className="inline-flex min-h-11 items-center text-sm font-medium text-primary underline underline-offset-4" href={`/organizations/${organizationId}/transport-lanes/${lane.id}`}>Open lane details</AppLink>
    </div>
  </article>
}

function LaneStatus({ lane }: { lane: Lane }) {
  const zoneFinding = lane.missing.some(value => ['MISSING_ZONES', 'INACTIVE_ZONE', 'INCOMPATIBLE_ZONES', 'COST_ZONE_MISMATCH'].includes(value))
  return <section aria-label="Lane configuration summary" className="space-y-5">
    <header className="flex flex-wrap items-start justify-between gap-3"><div><p className="text-xs font-semibold uppercase tracking-[0.14em] text-muted-foreground">Saved configuration</p><h3 className="mt-1 text-lg font-semibold">Lane configuration status</h3></div><span className={`rounded-full border px-3 py-1 text-sm font-semibold ${laneStatusClasses(lane.status)}`}>{lane.status}</span></header>
    <dl className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4">
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Origin storage zone ID</dt><dd className="mt-2 break-all text-sm font-medium">{lane.originZoneId ?? 'Not configured'}</dd></div>
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Destination storage zone ID</dt><dd className="mt-2 break-all text-sm font-medium">{lane.destinationZoneId ?? 'Not configured'}</dd></div>
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Current effective cost</dt><dd className="mt-2 break-words text-lg font-semibold numeric-data">{lane.currentCost ? `${lane.currentCost.costAmount} ${lane.currentCost.currencyCode}` : 'Unavailable'}</dd></div>
      <div className="rounded-2xl bg-muted/50 p-4"><dt className="text-xs uppercase tracking-wide text-muted-foreground">Current journey duration</dt><dd className="mt-2 text-lg font-semibold numeric-data">{lane.currentCost ? `${lane.currentCost.durationMinutes} minutes` : 'Unavailable'}</dd></div>
    </dl>
    <div className="flex flex-wrap items-center gap-2 text-sm"><span className="font-medium">Zone compatibility:</span><span className={`rounded-full border px-2.5 py-1 ${zoneFinding ? 'border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200' : lane.status === 'CONFIGURED' ? 'border-emerald-600/30 bg-emerald-600/10 text-emerald-800 dark:text-emerald-200' : 'border-border bg-muted text-muted-foreground'}`}>{zoneFinding ? 'Review required' : lane.status === 'CONFIGURED' ? 'Confirmed by current server status' : 'Not confirmed by current server status'}</span></div>
    {lane.missing.length > 0 && <ul aria-label="Configuration findings" className="grid gap-2 sm:grid-cols-2">{lane.missing.map(value => <li key={value} className="rounded-xl border border-amber-500/30 bg-amber-500/5 p-3 text-sm">{missingLabels[value]}</li>)}</ul>}
    <p className="break-words text-xs text-muted-foreground">Configuration checked at (as returned): <time dateTime={lane.asOf}>{lane.asOf}</time>. Latest approved revision: <span className="numeric-data">{lane.latestRevision}</span>{lane.latestEffectiveAt && <> · effective time (as returned): <time dateTime={lane.latestEffectiveAt}>{lane.latestEffectiveAt}</time></>}.</p>
  </section>
}

export function LanePage() {
  const { organizationId, laneId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && laneId && <LaneDetail key={`${organizationId}:${laneId}`} organizationId={organizationId} laneId={laneId} />}</OrganizationPage>
}

function LaneDetail({ organizationId, laneId }: { organizationId: string, laneId: string }) {
  const control = useLaneControl(organizationId, laneId)
  const { state, lane, history, currencies, busy, refreshing } = control
  if (lane.isPending || history.isPending || currencies.isPending) return <StateMessage state="loading" title="Loading lane configuration" description="Checking costs, history and your access." />
  if (state.phase === 'NEEDS_RECONCILIATION') return <div className="space-y-4"><StateMessage state="unavailable" title="Lane state needs reconciliation" description="A write may have completed, but the latest lane and history could not be confirmed. No further lane changes are available until they are reloaded." />{state.error !== null && <CommandError error={state.error} />}<Button disabled={busy} onClick={() => { void control.reconcileUncertainResult() }}>{busy ? 'Reloading lane and history…' : 'Reload lane and history before continuing'}</Button></div>
  if (lane.isError || history.isError || currencies.isError) return <div className="space-y-4"><StateMessage state="unavailable" title="Lane configuration unavailable" description={errorMessage(lane.error ?? history.error ?? currencies.error)} /><Button disabled={busy} onClick={() => { void control.reload() }}>Reload saved configuration</Button></div>
  const current = lane.data
  const review = state.review
  const upcomingCount = history.data.items.filter(revision => !revision.cancellation && isAfterInstant(revision.effectiveAt, current.asOf)).length
  return <section className="space-y-7">
    <header className="rounded-3xl border border-border bg-card p-5 shadow-sm sm:p-7"><AppLink href={`/organizations/${organizationId}/transport-lanes`} className="inline-flex min-h-11 items-center text-sm text-primary underline underline-offset-4">All transport lanes</AppLink><div className="mt-3 flex flex-wrap items-end justify-between gap-3"><div><p className="text-xs font-semibold uppercase tracking-[0.14em] text-muted-foreground">Transport lane</p><h2 className="mt-1 break-words text-3xl font-semibold">{current.originStoreName} → {current.destinationStoreName}</h2></div><span aria-label={`Configuration status: ${current.status}`} className={`rounded-full border px-3 py-1 text-sm font-semibold ${laneStatusClasses(current.status)}`}>{current.status}</span></div><p className="mt-3 break-all text-xs text-muted-foreground">Lane {current.id} · configuration version {current.version}</p></header>
    {state.notice && <p role="status">{state.notice}</p>}
    <Button variant="outline" disabled={refreshing || busy} onClick={() => { void control.reload() }}>Reload saved configuration</Button>
    {state.error !== null && <CommandError error={state.error} />}
    {busy && <StateMessage state="loading" title="Checking saved configuration" description="Waiting for the saved lane and revision history." />}
    {refreshing && <StateMessage state="loading" title="Refreshing configuration" description="Checking saved revisions." />}
    <div hidden={refreshing} className="space-y-7">
      <div className={panelClass}><LaneStatus lane={current} /></div>
      {current.missing.includes('INACTIVE_STORE')
        ? <section className={panelClass}><h3 className="text-xl font-semibold">Lane recovery unavailable</h3><p className="text-sm">An endpoint store is archived. Future costs can still be cancelled for audit, but transport cannot be re-enabled while that store remains archived.</p></section>
        : <LaneSetupForm key={`setup:${current.version}:${state.preparedDraft ? 'prepared' : 'live'}`} organizationId={organizationId} lane={current} draft={state.preparedDraft ?? undefined} saving={busy || Boolean(review)} onSubmit={body => { void control.saveLane(body) }} />}
      {!current.active && !current.missing.includes('INACTIVE_STORE') && <p className="text-sm text-muted-foreground">To recover this lane, select compatible active zones, enable the lane and save. Approving a new cost is a separate action after the lane is enabled.</p>}
      <Button variant="outline" disabled={refreshing || busy || Boolean(review)} onClick={() => { void control.reviewScheduledCosts() }}>Review and cancel scheduled costs</Button>
      {review && state.phase === 'REVIEWING' && <ScheduleCancellationReview review={review} reason={state.reason} confirmed={state.confirmed} saving={busy} onReasonChange={control.setReason} onConfirmedChange={control.setConfirmed} onCancel={() => { void control.cancelSchedule() }} onClose={control.closeReview} />}
      {current.active && !current.missing.some(value => ['INACTIVE_STORE', 'MISSING_ZONES', 'INACTIVE_ZONE', 'INCOMPATIBLE_ZONES'].includes(value)) && <CostRevisionForm key={`cost:${current.version}`} lane={current} codes={currencies.data.codes} saving={busy || Boolean(review)} onSubmit={body => { void control.approveCost(body) }} />}
      <section aria-labelledby="cost-history-heading" className="space-y-5"><header><p className="text-xs font-semibold uppercase tracking-[0.14em] text-primary">Approved cost revisions</p><h3 id="cost-history-heading" className="mt-1 text-2xl font-semibold">Cost history</h3><p className="mt-2 text-sm text-muted-foreground">Validity starts at the recorded effective time and ends just before the next revision takes effect. Future approvals do not change today's cost. Zone identifiers preserve each revision's original compatibility evidence.</p></header>
        <div aria-label="Upcoming schedule summary" className="flex flex-wrap items-center justify-between gap-3 rounded-2xl border border-primary/30 bg-primary/5 p-4"><div><p className="font-semibold">Upcoming scheduled revisions</p><p className="text-sm text-muted-foreground">Count for this history page; each revision's UTC effective time is shown below.</p></div><span className="rounded-full border border-primary/30 px-3 py-1 text-sm font-semibold">{upcomingCount} on this page</span></div>
        {!history.data.items.length && <p>No cost revisions have been approved.</p>}
        {history.data.items.map(revision => <RevisionEntry key={revision.id} revision={revision} lane={current} />)}
        <div className="flex gap-3"><Button variant="outline" disabled={!control.historyOffset} onClick={() => { control.setHistoryOffset(Math.max(0, control.historyOffset - 25)) }}>Newer revisions</Button><Button variant="outline" disabled={!history.data.hasMore} onClick={() => { control.setHistoryOffset(control.historyOffset + 25) }}>Older revisions</Button></div>
      </section>
    </div>
  </section>
}

function RevisionEntry({ revision, lane }: { revision: Revision, lane: Lane }) {
  const cancelled = revision.cancellation !== null
  const scheduled = !cancelled && isAfterInstant(revision.effectiveAt, lane.asOf)
  const current = lane.currentCost?.id === revision.id
  const incompatibleEvidence = revision.originZoneId !== lane.originZoneId || revision.destinationZoneId !== lane.destinationZoneId
  const state = cancelled ? 'Cancelled scheduled revision' : scheduled ? 'Scheduled future revision' : current ? 'Current compatible effective cost' : 'Effective historical revision'
  const details: Array<[string, string]> = [
    ['Revision identity', revision.id],
    ['Effective from (UTC)', revision.effectiveAt],
    ['Effective until (exclusive, UTC)', cancelled ? 'No active validity interval; this revision was cancelled.' : revision.validUntil ?? 'No later active revision approved'],
    ['Approved at (UTC)', revision.recordedAt],
    ['Approving membership', revision.recordedByMembershipId],
    ['Origin zone', revision.originZoneId ?? 'Unconfigured legacy evidence'],
    ['Destination zone', revision.destinationZoneId ?? 'Unconfigured legacy evidence'],
    ['Declared temperature class', revision.temperatureClass ?? 'Unconfigured legacy evidence'],
  ]
  if (revision.cancellation) details.push(
    ['Cancelled by membership', revision.cancellation.cancelledByMembershipId],
    ['Cancellation reason', revision.cancellation.reason],
    ['Cancelled at (UTC)', revision.cancellation.cancelledAt],
  )
  const statusClass = cancelled ? 'border-border bg-muted text-muted-foreground'
    : scheduled ? 'border-primary/30 bg-primary/10 text-primary'
      : current ? 'border-emerald-600/30 bg-emerald-600/10 text-emerald-800 dark:text-emerald-200'
        : 'border-border bg-card text-foreground'
  return <article className="space-y-5 rounded-3xl border border-border bg-card p-5 shadow-sm sm:p-6">
    <header className="flex flex-wrap items-start justify-between gap-3"><h4 className="text-lg font-semibold">Revision {revision.revision}</h4><span className={`rounded-full border px-3 py-1 text-sm font-medium ${statusClass}`}>{state}</span></header>
    {incompatibleEvidence && <p className="rounded-xl border border-amber-500/30 bg-amber-500/5 p-3 text-sm text-muted-foreground">Historical zone evidence differs from the lane's current zone pair.</p>}
    <p className="break-words font-medium numeric-data">{revision.costAmount} {revision.currencyCode} · {revision.durationMinutes} minutes</p>
    <dl className="grid gap-4 text-sm sm:grid-cols-2">{details.map(([label, value]) => <div key={label}><dt className="text-muted-foreground">{label}</dt><dd className="mt-1 break-all">{value}</dd></div>)}</dl>
  </article>
}
