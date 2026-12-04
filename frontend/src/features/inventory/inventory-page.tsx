import { useEffect, useMemo, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { useParams } from '@tanstack/react-router'
import { AppLink } from '@/components/app-link'
import { Button } from '@/components/ui/button'
import { Field, inputClass } from '@/components/form-field'
import { StateMessage } from '@/components/state-message'
import { ApiError, errorMessage } from '@/api/client'
import { listProducts } from '@/api/products'
import { listLots } from '@/api/lots'
import { listStorageLocations } from '@/api/storage-locations'
import { getStore } from '@/api/stores'
import type { Store } from '@/api/stores'
import {
  getInventoryCommandOutcome, getInventorySnapshot, listInventoryAllocations, listInventoryAvailableByLot,
  listInventoryFindings, listInventoryMovements, listInventoryPositions,
  listInventoryReconciliations, listPendingInventoryCommandIntents, prepareInventoryCommandIntent,
  executeInventoryCommandIntent, reconcileInventory, repairInventoryProjection,
} from '@/api/inventory'
import type {
  AvailableByLot, InventoryAllocation, InventoryCommandIntent, InventoryCommandIntentOperation, ProjectionRepair,
  Reconciliation, ReconciliationFinding, StockPosition,
} from '@/api/inventory'
import { OrganizationPage } from '../organizations/organization-page'
import { useTenantKey, useTenantRequests } from '../organizations/tenant-requests'
import { subscribeAccessChanges } from '@/api/session-events'
import { InventoryCommandRecovery } from './inventory-command-recovery'
import { InventoryReceiptForm } from './inventory-receipt-form'
import { inventoryAllocationsForOperation, inventoryOperationChoices } from './inventory-permissions'
import type { OperationChoice } from './inventory-permissions'

const refresh = { refetchOnWindowFocus: true, staleTime: 0 } as const

export function InventoryPage() {
  const { organizationId, storeId } = useParams({ strict: false })
  return <OrganizationPage organizationId={organizationId}>{organizationId && storeId && <InventoryWorkspace key={storeId} organizationId={organizationId} storeId={storeId} />}</OrganizationPage>
}

function InventoryWorkspace({ organizationId, storeId }: { organizationId: string, storeId: string }) {
  const scope = useTenantKey()
  const [, actorId, scopedOrganizationId] = scope
  const client = useQueryClient()
  const [productId, setProductId] = useState('')
  const [lotId, setLotId] = useState('')
  const [locationId, setLocationId] = useState('')
  const [offset, setOffset] = useState(0)
  const [intentOffset, setIntentOffset] = useState(0)
  const [selectedPositionId, setSelectedPositionId] = useState('')
  const [commandResetVersion, setCommandResetVersion] = useState(0)
  const [recoveryIntent, setRecoveryIntent] = useState<InventoryCommandIntent | null>(null)
  const store = useQuery({ queryKey: [...scope, 'store', storeId], queryFn: ({ signal }) => getStore(organizationId, storeId, signal), ...refresh })
  const canRead = Boolean(store.data?.allowedActions.includes('READ_INVENTORY'))
  const filters = { productId: productId || undefined, lotId: lotId || undefined, locationId: locationId || undefined, offset, limit: 25 }
  const hasPositionFilters = Boolean(productId || lotId || locationId)
  const inventoryKey = [...scope, 'inventory', storeId] as const
  const intents = useQuery({ queryKey: [...inventoryKey, 'command-intents', { offset: intentOffset, limit: 100 }], enabled: canRead,
    queryFn: ({ signal }) => listPendingInventoryCommandIntents(organizationId, storeId, signal, { offset: intentOffset, limit: 100 }),
    refetchOnWindowFocus: true, staleTime: 0, gcTime: 0 })
  const receiptIntent = useQuery({ queryKey: [...inventoryKey, 'command-intents', 'subject', 'receipt-document'], enabled: canRead,
    queryFn: ({ signal }) => listPendingInventoryCommandIntents(organizationId, storeId, signal, { limit: 1, subject: 'receipt-document' }),
    refetchOnWindowFocus: true, staleTime: 0, gcTime: 0 })
  const selectedIntent = useQuery({ queryKey: [...inventoryKey, 'command-intents', 'subject', `position:${selectedPositionId}`], enabled: canRead && Boolean(selectedPositionId),
    queryFn: ({ signal }) => listPendingInventoryCommandIntents(organizationId, storeId, signal, { limit: 1, subject: `position:${selectedPositionId}` }),
    refetchOnWindowFocus: true, staleTime: 0, gcTime: 0 })
  const pendingIntents = intents.data?.items ?? []
  const recoveryIntents = recoveryIntent && !pendingIntents.some(intent => intent.id === recoveryIntent.id)
    ? [...pendingIntents, recoveryIntent] : pendingIntents
  const intentsLoaded = Boolean(intents.data) && !intents.isError
  const receiptIntentLoaded = receiptIntent.isFetched && !receiptIntent.isError
  const pendingReceiptIntent = (receiptIntent.data?.items.length ?? 0) > 0 || recoveryIntent?.subject === 'receipt-document'
  const selectedIntentLoaded = selectedIntent.isFetched && !selectedIntent.isError
  const pendingSelectedIntent = (selectedIntent.data?.items.length ?? 0) > 0 || recoveryIntent?.subject === `position:${selectedPositionId}`
  const intentError = intents.error ?? receiptIntent.error ?? selectedIntent.error
  const positions = useQuery({ queryKey: [...inventoryKey, 'positions', filters], enabled: canRead, queryFn: ({ signal }) => listInventoryPositions(organizationId, storeId, filters, signal), ...refresh })
  const availability = useQuery({ queryKey: [...inventoryKey, 'availability', filters], enabled: canRead, queryFn: ({ signal }) => listInventoryAvailableByLot(organizationId, storeId, filters, signal), ...refresh })
  const products = useQuery({ queryKey: [...scope, 'catalog', 'products', 'inventory'], enabled: canRead, queryFn: ({ signal }) => listProducts(organizationId, 'ACTIVE', '', 0, signal), ...refresh })
  const lots = useQuery({ queryKey: [...scope, 'catalog', 'lots', 'inventory', productId], enabled: canRead, queryFn: ({ signal }) => listLots(organizationId, productId || undefined, false, 0, signal), ...refresh })
  const locations = useQuery({ queryKey: [...inventoryKey, 'locations'], enabled: canRead, queryFn: ({ signal }) => listStorageLocations(organizationId, storeId, false, '', 0, signal), ...refresh })
  const selectedSnapshot = useQuery({ queryKey: [...inventoryKey, 'snapshot', selectedPositionId], enabled: canRead && Boolean(selectedPositionId), queryFn: ({ signal }) => getInventorySnapshot(organizationId, storeId, selectedPositionId, signal), ...refresh })
  const selected = selectedPositionId ? selectedSnapshot.data : undefined
  const commandRefresh = async (resetIntentPage = false) => {
    if (resetIntentPage) setIntentOffset(0)
    await Promise.all([
      client.invalidateQueries({ queryKey: inventoryKey }),
      client.invalidateQueries({ queryKey: [...scope, 'store', storeId] }),
    ])
  }
  const commandResolved = async () => {
    await commandRefresh(true)
    setCommandResetVersion(value => value + 1)
  }
  useEffect(() => subscribeAccessChanges(changed => {
    if (changed !== organizationId) return
    setRecoveryIntent(null)
    void client.invalidateQueries({ queryKey: ['tenant', actorId, scopedOrganizationId, 'store', storeId] }, { cancelRefetch: false })
    void client.invalidateQueries({ queryKey: ['tenant', actorId, scopedOrganizationId, 'inventory', storeId] }, { cancelRefetch: false })
  }), [client, organizationId, actorId, scopedOrganizationId, storeId])

  if (store.isPending) return <StateMessage state="loading" title="Checking store access" description="Resolving your current store permissions." />
  if (store.isError) return <Unavailable title="Store unavailable" error={store.error} retry={() => { void store.refetch() }} />
  if (!canRead) return <StateMessage state="forbidden" title="Inventory access unavailable" description="Your current store assignment does not include inventory reading. Ask a store administrator to review your access." />

  return <section className="inventory-workspace space-y-8">
    <header className="inventory-page-header">
      <div className="inventory-page-intro">
        <p className="editorial-eyebrow"><span aria-hidden="true" />Store inventory</p>
        <h2>Inventory</h2>
        <p>Review saved stock by product, lot and storage location. Physical quantity remains unknown until an opening count or receipt is recorded.</p>
      </div>
      <div className="inventory-store-context" aria-label="Current inventory scope">
        <span>Current store</span>
        <AppLink href={`/organizations/${organizationId}/stores/${storeId}`}>{store.data.name}</AppLink>
        <p>{store.data.active ? 'Active store' : 'Archived store'} · store-scoped records</p>
      </div>
    </header>

    <nav className="inventory-action-bar" aria-label="Inventory actions">
      {store.data.allowedActions.includes('RECEIVE_STOCK') && <a href="#inventory-receipt">Record a physical receipt</a>}
      <a href="#inventory-position-list">Review stock positions</a>
      <a href="#inventory-reconciliation">Review reconciliation</a>
    </nav>

    <section aria-label="Inventory filters" className="inventory-filter-panel">
      <header><div><p className="editorial-eyebrow"><span aria-hidden="true" />Current store scope</p><h3>Filter stock positions</h3></div><p>Filters apply to the server-paginated position list. Quantities remain in their recorded units.</p></header>
      <div className="inventory-filter-controls">
        <Field label="Product">{id => <select id={id} value={productId} onChange={event => { setProductId(event.target.value); setLotId(''); setOffset(0); setSelectedPositionId('') }} className={inputClass}><option value="">All products</option>{products.data?.items.map(product => <option key={product.id} value={product.id}>{product.sku} · {product.name}</option>)}</select>}</Field>
        <Field label="Lot">{id => <select id={id} value={lotId} onChange={event => { setLotId(event.target.value); setOffset(0); setSelectedPositionId('') }} className={inputClass}><option value="">All lots</option>{lots.data?.items.map(lot => <option key={lot.id} value={lot.id}>{lot.lotCode}</option>)}</select>}</Field>
        <Field label="Storage location">{id => <select id={id} value={locationId} onChange={event => { setLocationId(event.target.value); setOffset(0); setSelectedPositionId('') }} className={inputClass}><option value="">All locations</option>{locations.data?.items.map(location => <option key={location.id} value={location.id}>{location.code} · {location.name}</option>)}</select>}</Field>
      </div>
      {hasPositionFilters && <div className="mt-4 flex justify-end"><Button type="button" variant="outline" onClick={() => { setProductId(''); setLotId(''); setLocationId(''); setOffset(0); setSelectedPositionId('') }}>Clear filters</Button></div>}
      {(products.isPending || lots.isPending || locations.isPending) && <p role="status" className="inventory-inline-status">Loading product, lot and location filters…</p>}
    </section>
    {(products.isError || lots.isError || locations.isError) && <p role="status" className="rounded-xl border border-border p-4 text-sm text-muted-foreground">Some catalog labels are unavailable. Inventory remains scoped and can still be reviewed by its saved record references.</p>}
    {intents.isPending && <p role="status" className="inventory-inline-status">Checking saved inventory operations before enabling recovery.</p>}
    {intentError && <Unavailable title="Pending inventory operations could not be checked" error={intentError} retry={() => { void client.invalidateQueries({ queryKey: [...inventoryKey, 'command-intents'] }) }} />}
    {(intentsLoaded || recoveryIntent !== null) && <InventoryCommandRecovery key={`${actorId}:${organizationId}:${storeId}`} actorId={actorId} organizationId={organizationId} storeId={storeId} intents={recoveryIntents} offset={intentOffset} hasMore={intents.data?.hasMore ?? false} onPageChange={setIntentOffset} onUpdated={commandRefresh} onResolved={async intentId => { setRecoveryIntent(current => current?.id === intentId ? null : current); await commandResolved() }} />}
    <InventoryReceiptForm key={`${organizationId}:${storeId}:${commandResetVersion}`} organizationId={organizationId} storeId={storeId} store={store.data} products={products.data?.items ?? []} locations={locations.data?.items ?? []} scope={inventoryKey} intentsLoaded={receiptIntentLoaded} pendingIntent={pendingReceiptIntent} onPrepared={setRecoveryIntent} onCommitted={() => commandRefresh(true)} />
    <section id="inventory-position-list" className="inventory-position-list" aria-label="Stock positions">
      <div className="inventory-section-heading"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Saved ledger view</p><h3>Stock positions</h3></div><p>Choose a position to inspect its current buckets, evidence and allowed operations.</p></div>
      {positions.isPending ? <StateMessage state="loading" title="Loading inventory" description="Reading the latest saved stock positions." /> : positions.isError ? <Unavailable title="Inventory could not be loaded" error={positions.error} retry={() => { void positions.refetch() }} /> : positions.data.items.length === 0 ? <StateMessage state="empty" title="No stock positions in this view" description="There are no recorded stock rows for the selected product, lot and location filters." /> : <>
      <PositionTable items={positions.data.items} productNames={new Map((products.data?.items ?? []).map(item => [item.id, `${item.sku} · ${item.name}`]))} lotNames={new Map((lots.data?.items ?? []).map(item => [item.id, item.lotCode]))} locationNames={new Map((locations.data?.items ?? []).map(item => [item.id, `${item.code} · ${item.name}`]))} selectedId={selectedPositionId} onSelect={id => setSelectedPositionId(id)} />
      {availability.isError ? <p role="alert" className="text-sm">Availability by lot could not be refreshed: {errorMessage(availability.error)}</p> : availability.data && <AvailabilityTable items={availability.data.items} lotNames={new Map((lots.data?.items ?? []).map(item => [item.id, item.lotCode]))} locationNames={new Map((locations.data?.items ?? []).map(item => [item.id, `${item.code} · ${item.name}`]))} observedAt={availability.data.observedAt} />}
      <nav aria-label="Stock position pages" className="inventory-pagination"><Button variant="outline" disabled={offset === 0} onClick={() => { setOffset(value => Math.max(0, value - 25)); setSelectedPositionId('') }}>Previous positions</Button><span>Positions {offset + 1}–{offset + positions.data.items.length}</span><Button variant="outline" disabled={!positions.data.hasMore} onClick={() => { setOffset(value => value + 25); setSelectedPositionId('') }}>Next positions</Button></nav>
      </>}
    </section>

    {selectedPositionId && selectedSnapshot.isPending && <StateMessage state="loading" title="Refreshing selected position" description="Reading the current saved version before showing any stock operation." />}
    {selectedSnapshot.isError && <Unavailable title="Position could not be refreshed" error={selectedSnapshot.error} retry={() => { void selectedSnapshot.refetch() }} />}
    {selected && <SelectedPosition key={`${organizationId}:${storeId}:${selected.id}:${commandResetVersion}`} organizationId={organizationId} storeId={storeId} store={store.data} position={selected} scope={inventoryKey} intentsLoaded={selectedIntentLoaded} pendingIntent={pendingSelectedIntent} onPrepared={setRecoveryIntent} onCommitted={() => commandRefresh(true)} />}
    <ReconciliationPanel organizationId={organizationId} storeId={storeId} canReconcile={store.data.allowedActions.includes('RECONCILE_INVENTORY')} canRemediate={store.data.allowedActions.includes('REMEDIATE_INVENTORY')} scope={inventoryKey} onReviewPosition={setSelectedPositionId} onCommitted={commandRefresh} />
  </section>
}

export function PositionTable({ items, productNames, lotNames, locationNames, selectedId, onSelect }: { items: StockPosition[], productNames: Map<string, string>, lotNames: Map<string, string>, locationNames: Map<string, string>, selectedId: string, onSelect: (id: string) => void }) {
  return <div className="inventory-table-frame">
    <p id="inventory-table-scroll-hint" className="inventory-table-hint">On a narrow screen, focus the table region and scroll horizontally to compare every stock bucket.</p>
    <div role="region" aria-label="Stock positions table" aria-describedby="inventory-table-scroll-hint" tabIndex={0} className="inventory-table-scroll">
      <table className="inventory-position-table"><caption>Stock by product, lot and storage location</caption><thead><tr>{['Product', 'Lot', 'Location', 'On hand', 'Reserved', 'Quarantined', 'Other blocked', 'Available', 'Version', 'Observed'].map(label => <th key={label} scope="col">{label}</th>)}<th scope="col">Details</th></tr></thead><tbody>{items.map(position => {
    const unknown = position.initialization === 'NOT_INITIALIZED' || position.onHand === null
    return <tr key={position.id} className={`border-t border-border ${selectedId === position.id ? 'bg-accent/50' : ''}`}>
      <td>{productNames.get(position.productId) ?? position.productId}</td><td>{lotNames.get(position.lotId) ?? position.lotId}</td><td>{locationNames.get(position.locationId) ?? position.locationId}</td>
      {[['On hand', position.onHand], ['Reserved', position.reserved], ['Quarantined', position.quarantined], ['Other blocked', position.otherBlocked], ['Available', position.available]].map(([label, quantity]) => <td key={String(label)} className="numeric-data">{unknown || quantity === null ? <span className="inventory-unknown-value">Unknown</span> : `${quantity} ${position.unit}`}</td>)}
      <td className="numeric-data">v{position.version}</td><td><time dateTime={position.observedAt}>{new Date(position.observedAt).toLocaleString()}</time></td><td><Button variant="outline" aria-pressed={selectedId === position.id} onClick={() => onSelect(position.id)}>{selectedId === position.id ? 'Selected' : 'Review position'}</Button></td>
    </tr>
  })}</tbody></table>
    </div>
  </div>
}

function AvailabilityTable({ items, lotNames, locationNames, observedAt }: { items: AvailableByLot[], lotNames: Map<string, string>, locationNames: Map<string, string>, observedAt: string }) {
  return <section aria-label="Available stock by lot" className="inventory-availability-panel"><div className="inventory-section-heading"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Separate point-in-time read</p><h3>Availability by lot and position</h3></div><p>Observed <time dateTime={observedAt}>{new Date(observedAt).toLocaleString()}</time>.</p></div><ul>{items.map(item => <li key={item.positionId}><p className="font-medium">Lot {lotNames.get(item.lotId) ?? item.lotId}</p><p>{locationNames.get(item.locationId) ?? item.locationId}</p><p className="numeric-data mt-2">Available: {item.initialization === 'NOT_INITIALIZED' || item.available === null ? 'Unknown' : `${item.available} ${item.unit}`}</p><p className="text-muted-foreground">{item.trust} · position version {item.positionVersion}</p></li>)}</ul></section>
}

function SelectedPosition({ organizationId, storeId, store, position, scope, intentsLoaded, pendingIntent, onPrepared, onCommitted }: { organizationId: string, storeId: string, store: Store, position: StockPosition, scope: readonly unknown[], intentsLoaded: boolean, pendingIntent: boolean, onPrepared: (intent: InventoryCommandIntent) => void, onCommitted: () => Promise<void> }) {
  const { id, initialization, trust, onHand, reserved, quarantined, otherBlocked, available, unit, version } = position
  const history = useQuery({ queryKey: [...scope, 'movements', id], queryFn: ({ signal }) => listInventoryMovements(organizationId, storeId, id, 0, signal), ...refresh })
  const allocations = useQuery({ queryKey: [...scope, 'allocations', id], queryFn: ({ signal }) => listInventoryAllocations(organizationId, storeId, id, signal), ...refresh })
  const metrics = [['On hand', onHand], ['Reserved', reserved], ['Quarantined', quarantined], ['Other blocked', otherBlocked], ['Available', available]] as const
  return <section className="inventory-position-inspector" aria-label="Selected inventory position">
    <header className="inventory-position-heading"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Selected stock position</p><h3>Position details</h3></div><p>Position {id} · version {version} · observed <time dateTime={position.observedAt}>{new Date(position.observedAt).toLocaleString()}</time></p></header>
    {initialization === 'NOT_INITIALIZED' ? <StateMessage state="unavailable" title="Physical quantity is unknown" description="No verified opening count has been recorded. This is not a zero balance; receive or count physical stock before relying on availability." /> : <dl className="inventory-position-metrics">{metrics.map(([label, value]) => <div key={label}><dt>{label}</dt><dd className="numeric-data">{value === null ? 'Unknown' : `${value} ${unit}`}</dd></div>)}</dl>}
    {trust === 'FROZEN' && <p role="status" className="inventory-frozen-status">This position is frozen for review. New operations may be rejected until its evidence is reconciled.</p>}
    <InventoryOperations organizationId={organizationId} storeId={storeId} store={store} position={position} allocations={allocations.data?.items ?? []} intentsLoaded={intentsLoaded} pendingIntent={pendingIntent} onPrepared={onPrepared} onCommitted={onCommitted} />
    <div className="inventory-position-history">
      <section aria-label="Reservation and hold status"><h4>Reservations and holds</h4>{allocations.isPending ? <p role="status">Loading allocation history…</p> : allocations.isError ? <p role="alert">{errorMessage(allocations.error)}</p> : allocations.data.items.length === 0 ? <p>No active or historical allocations are recorded for this position.</p> : <ul>{allocations.data.items.map(item => <li key={item.id} className="numeric-data">{item.bucket} · {item.remaining} {unit} · {item.state} · version {item.version}{item.ownedByCurrentUser ? ' · created by you' : ''}</li>)}</ul>}</section>
      <section aria-label="Movement history"><h4>Movement history</h4>{history.isPending ? <p role="status">Loading committed movements…</p> : history.isError ? <p role="alert">{errorMessage(history.error)}</p> : history.data.items.length === 0 ? <p>No movement has been recorded yet.</p> : <ol>{history.data.items.map(item => <li key={item.id}><div><strong>{item.operation.replaceAll('_', ' ')}</strong><time dateTime={item.recordedAt}>{new Date(item.recordedAt).toLocaleString()}</time></div><p className="numeric-data">On hand {signed(item.deltaOnHand)} · reserved {signed(item.deltaReserved)} · quarantined {signed(item.deltaQuarantined)} · other blocked {signed(item.deltaOtherBlocked)}</p><p>{item.reason} · Evidence: {item.evidenceReference} · version {item.positionVersion}</p></li>)}</ol>}</section>
    </div>
  </section>
}

function InventoryOperations({ organizationId, storeId, store, position, allocations, intentsLoaded, pendingIntent, onPrepared, onCommitted }: { organizationId: string, storeId: string, store: Store, position: StockPosition, allocations: InventoryAllocation[], intentsLoaded: boolean, pendingIntent: boolean, onPrepared: (intent: InventoryCommandIntent) => void, onCommitted: () => Promise<void> }) {
  const tenantSignal = useTenantRequests()
  const submittingRef = useRef(false)
  const [submitting, setSubmitting] = useState(false)
  const [choice, setChoice] = useState<OperationChoice>('reserve')
  const [adjustmentDirection, setAdjustmentDirection] = useState<'increase' | 'decrease'>('increase')
  const [quantity, setQuantity] = useState('')
  const [reason, setReason] = useState('')
  const [evidenceReference, setEvidenceReference] = useState('')
  const [allocationId, setAllocationId] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [submissionError, setSubmissionError] = useState('')
  const choices = useMemo(() => inventoryOperationChoices(store.allowedActions), [store.allowedActions])
  const activeChoice = choices.find(action => action.value === choice) ?? choices[0]
  const effectiveChoice = activeChoice?.value ?? choice
  const manager = store.allowedActions.includes('MANAGE_INVENTORY_ALLOCATIONS')
  const matchingAllocations = inventoryAllocationsForOperation(allocations, effectiveChoice, manager)
  const requiresAllocation = effectiveChoice === 'release' || effectiveChoice === 'releaseHold'
  const canChangeStock = Boolean(activeChoice && position.initialization === 'INITIALIZED' && position.trust !== 'FROZEN')
  const validQuantity = Number.isSafeInteger(Number(quantity)) && Number(quantity) > 0
  const valid = intentsLoaded && !pendingIntent && canChangeStock && confirmed && !submitting && validQuantity && reason.trim() && evidenceReference.trim() && (!requiresAllocation || Boolean(allocationId))

  async function submit() {
    if (!valid || !activeChoice || submittingRef.current) return
    const requestId=crypto.randomUUID()
    const payload={ requestId, positionId: position.id, allocationId: allocationId || null, expectedVersion: position.version,
      quantity: effectiveChoice === 'adjust' && adjustmentDirection === 'decrease' ? -Number(quantity) : Number(quantity),
      reason: reason.trim(), evidenceReference: evidenceReference.trim() }
    submittingRef.current=true
    setSubmitting(true)
    setSubmissionError('')
    let preparedIntent: InventoryCommandIntent | undefined
    try {
      preparedIntent=await prepareInventoryCommandIntent(organizationId,storeId,{
        prepareId:crypto.randomUUID(),operation:operationFor(effectiveChoice),payload,
      },tenantSignal())
      await executeInventoryCommandIntent(organizationId,storeId,preparedIntent.id,tenantSignal())
      onPrepared(preparedIntent)
      setConfirmed(false);setQuantity('');setReason('');setEvidenceReference('');setAllocationId('')
      await onCommitted()
    } catch(error) {
      if (preparedIntent) onPrepared(preparedIntent)
      setSubmissionError(errorMessage(error))
      await onCommitted()
    } finally {
      submittingRef.current=false
      setSubmitting(false)
    }
  }

  if (!intentsLoaded) return <section className="inventory-operations-panel" aria-label="Inventory operations"><p role="status">Checking saved inventory operations before enabling a new command.</p></section>
  if (pendingIntent) return <section className="inventory-operations-panel" aria-label="Inventory operations"><p role="status">Resolve the saved operation in the recovery panel above before preparing another command for this position.</p></section>
  if (choices.length===0) return <p className="text-sm text-muted-foreground">Your current role has no stock-changing actions for this position.</p>
  return <section className="inventory-operations-panel" aria-label="Inventory operations">
    <div className="inventory-subsection-header"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Authorized action</p><h4>Stock operation</h4></div><p>Every request uses expected position version {position.version}. The server rechecks current permission, stock and safety evidence.</p></div>
    <form onSubmit={event => { event.preventDefault(); void submit() }} className="inventory-operation-form">
      <Field label="Operation">{id => <select id={id} value={choice} disabled={submitting} onChange={event => { setChoice(event.target.value as OperationChoice); setAllocationId('') }} className={inputClass}>{choices.map(action => <option key={action.value} value={action.value}>{action.label}</option>)}</select>}</Field>
      {effectiveChoice === 'adjust' && <Field label="Adjustment direction">{id => <select id={id} value={adjustmentDirection} disabled={submitting} onChange={event => setAdjustmentDirection(event.target.value as 'increase' | 'decrease')} className={inputClass}><option value="increase">Increase recorded on-hand</option><option value="decrease">Decrease recorded on-hand</option></select>}</Field>}
      <Field label={`${effectiveChoice === 'adjust' ? 'Adjustment amount' : 'Quantity'} (${position.unit})`}>{id => <input id={id} required inputMode="numeric" pattern="[0-9]+" min="1" value={quantity} disabled={submitting} onChange={event => setQuantity(event.target.value)} className={inputClass} />}</Field>
      {(requiresAllocation || choice === 'writeOff') && <Field label={requiresAllocation ? 'Reservation or hold to release' : 'Specific allocation to write off (optional)'}>{id => <select id={id} required={requiresAllocation} value={allocationId} disabled={submitting} onChange={event => setAllocationId(event.target.value)} className={inputClass}><option value="">{requiresAllocation ? (manager ? 'Choose an active allocation' : 'Choose an active allocation you own') : 'Use available stock'}</option>{matchingAllocations.map(allocation => <option key={allocation.id} value={allocation.id}>{allocation.bucket} · {allocation.remaining} {position.unit} · {allocation.id.slice(0, 8)}</option>)}</select>}</Field>}
      <Field label="Reason">{id => <textarea id={id} required maxLength={500} value={reason} disabled={submitting} onChange={event => setReason(event.target.value)} className={inputClass} />}</Field>
      <Field label="Evidence link or source reference">{id => <input id={id} required maxLength={256} value={evidenceReference} disabled={submitting} onChange={event => setEvidenceReference(event.target.value)} className={inputClass} />}</Field>
      {choice === 'sale' && <p className="rounded-xl border border-amber-500/40 bg-amber-50 p-4 text-sm text-amber-950 sm:col-span-2">A safety assessment describes current evidence; it does not grant permission to sell. The backend rechecks current lot, recall, expiry and storage evidence when committing the sale.</p>}
      <label className="flex items-start gap-3 text-sm sm:col-span-2"><input type="checkbox" checked={confirmed} disabled={submitting} onChange={event => setConfirmed(event.target.checked)} className="mt-1" />I reviewed this position, quantity, reason and evidence reference before submitting.</label>
      <div className="flex flex-wrap gap-3 sm:col-span-2"><Button type="submit" disabled={!valid}>{submitting ? 'Preparing and saving operation…' : activeChoice?.label ?? 'Save operation'}</Button></div>
      {submissionError && <p role="status" className="sm:col-span-2 rounded-xl border border-border p-4 text-sm">{submissionError} Check the recovery panel above before submitting a new command.</p>}
    </form>
  </section>
}

function operationFor(choice: OperationChoice): InventoryCommandIntentOperation {
  return ({ reserve: 'RESERVE', release: 'RELEASE', adjust: 'ADJUST', writeOff: 'WRITE_OFF', quarantine: 'QUARANTINE', hold: 'HOLD', releaseHold: 'RELEASE_HOLD', sale: 'SALE' } as const)[choice]
}

function ReconciliationPanel({ organizationId, storeId, canReconcile, canRemediate, scope, onReviewPosition, onCommitted }: { organizationId: string, storeId: string, canReconcile: boolean, canRemediate: boolean, scope: readonly unknown[], onReviewPosition: (positionId: string) => void, onCommitted: () => Promise<void> }) {
  const client = useQueryClient()
  const tenantSignal = useTenantRequests()
  const [recoveryRequired, setRecoveryRequired] = useState(false)
  const runs = useQuery({ queryKey: [...scope, 'reconciliations'], queryFn: ({ signal }) => listInventoryReconciliations(organizationId, storeId, signal), ...refresh })
  const reconcile = useMutation({ mutationKey: [...scope, 'reconcile'], retry: false, gcTime: 0, mutationFn: () => reconcileInventory(organizationId, storeId, tenantSignal()), onError: () => setRecoveryRequired(true), onSuccess: async () => { setRecoveryRequired(false); await onCommitted() } })
  async function recoverHistory() {
    const history = await runs.refetch()
    if (!history.error) { reconcile.reset(); setRecoveryRequired(false) }
  }
  const latest: Reconciliation | undefined = runs.data?.items[0]
  const findings = useQuery({ queryKey: [...scope, 'findings', latest?.id], enabled: Boolean(latest), queryFn: ({ signal }) => listInventoryFindings(organizationId, storeId, latest!.id, signal), ...refresh })
  return <section id="inventory-reconciliation" className="inventory-reconciliation-panel" aria-label="Inventory reconciliation">
    <header className="inventory-section-heading"><div><p className="editorial-eyebrow"><span aria-hidden="true" />Saved ledger check</p><h3>Reconciliation</h3></div><p>Compares saved position buckets with receipts, movements and allocation evidence. Findings require review; this view does not silently alter stock.</p></header>
    {runs.isPending ? <p role="status">Loading reconciliation history…</p> : runs.isError ? <Unavailable title="Reconciliation history unavailable" error={runs.error} retry={() => { void runs.refetch() }} /> : latest ? <div className="space-y-3 rounded-xl bg-muted/40 p-4"><p className="font-medium">Latest run: {latest.severity} · {latest.checkedPositions} positions checked</p><p className="text-sm text-muted-foreground">Completed {new Date(latest.completedAt).toLocaleString()}</p>{findings.isPending ? <p role="status">Reading findings…</p> : findings.isError ? <p role="alert">{errorMessage(findings.error)}</p> : findings.data.items.length ? <><p className="text-sm text-muted-foreground">Review each affected position. Projection rebuild is limited to organization administrators and requires valid immutable ledger and allocation evidence.</p><ul className="space-y-2">{findings.data.items.map(item => <li key={`${item.positionId}:${item.code}`} className="space-y-3 rounded-lg border border-border bg-background p-3 text-sm"><div className="flex flex-wrap items-center justify-between gap-3"><div><strong>{item.severity} · {item.code}</strong><p>Position {item.positionId}, version {item.positionVersion}</p><p>Expected: {item.expected ?? 'Unknown'} · observed: {item.observed ?? 'Unknown'}</p></div><Button variant="outline" onClick={() => onReviewPosition(item.positionId)}>Review position</Button></div>{canRemediate && item.severity === 'CRITICAL' && item.code === 'PROJECTION_MISMATCH' && <ProjectionRepairForm organizationId={organizationId} storeId={storeId} runId={latest.id} finding={item} scope={scope} onCommitted={async () => { await onCommitted(); await client.invalidateQueries({ queryKey: [...scope, 'reconciliations'] }) }} />}</li>)}</ul></> : <p role="status" className="text-sm">No discrepancies were returned for this run.</p>}</div> : <p className="text-sm text-muted-foreground">No reconciliation run has been saved for this store.</p>}
    {canReconcile && <div className="space-y-3"><Button disabled={reconcile.isPending || recoveryRequired} onClick={() => reconcile.mutate()}>{reconcile.isPending ? 'Checking saved evidence…' : 'Run inventory reconciliation'}</Button>{reconcile.isError && <div className="space-y-2"><p role="alert" className="text-sm">{errorMessage(reconcile.error)} Reload the reconciliation history before starting another run.</p><Button type="button" variant="outline" disabled={runs.isFetching} onClick={() => { void recoverHistory() }}>{runs.isFetching ? 'Reloading history…' : 'Reload reconciliation history'}</Button></div>}{reconcile.isSuccess && <p role="status" className="text-sm">Reconciliation finished. Review its findings above before any corrective action.</p>}</div>}
    {!canReconcile && <p className="text-sm text-muted-foreground">Your current assignment can review reconciliation history but cannot start a new run.</p>}
  </section>
}

function ProjectionRepairForm({ organizationId, storeId, runId, finding, scope, onCommitted }: { organizationId: string, storeId: string, runId: string, finding: ReconciliationFinding, scope: readonly unknown[], onCommitted: () => Promise<void> }) {
  const tenantKey = useTenantKey()
  const tenantSignal = useTenantRequests()
  const [reason, setReason] = useState('')
  const [evidenceReference, setEvidenceReference] = useState('')
  const [confirmed, setConfirmed] = useState(false)
  const [draft, setDraft] = useState<ProjectionRepair | null>(null)
  const [recoveryError, setRecoveryError] = useState('')
  const [recovered, setRecovered] = useState(false)
  const position = useQuery({ queryKey: [...scope, 'snapshot', finding.positionId], queryFn: ({ signal }) => getInventorySnapshot(organizationId, storeId, finding.positionId, signal), ...refresh })
  const mutation = useMutation({ mutationKey: [...tenantKey, 'inventory', storeId, 'projection-repair', runId, finding.positionId], retry: false, gcTime: 0, mutationFn: (body: ProjectionRepair) => repairInventoryProjection(organizationId, storeId, runId, finding.positionId, body, tenantSignal()), onSuccess: async () => { setDraft(null); setConfirmed(false); setRecovered(false); await onCommitted() } })
  const definitelyRejected = mutation.error instanceof ApiError && mutation.error.status >= 400 && mutation.error.status < 500
  const current = position.data
  const canSubmit = current?.trust === 'FROZEN' && confirmed && !draft && !mutation.isPending && reason.trim() && evidenceReference.trim()
  function submit() {
    if (!canSubmit || !current) return
    const body: ProjectionRepair = { requestId: crypto.randomUUID(), expectedVersion: current.version, reason: reason.trim(), evidenceReference: evidenceReference.trim() }
    setDraft(body); setRecoveryError(''); setRecovered(false); mutation.mutate(body)
  }
  async function recover() {
    if (!draft) return
    try {
      await getInventoryCommandOutcome(organizationId, storeId, 'REMEDIATE', draft.requestId, tenantSignal())
      mutation.reset(); setDraft(null); setRecovered(true); await onCommitted()
    } catch (error) {
      setRecoveryError(error instanceof ApiError && error.status === 404 ? 'No committed repair is visible for this request key yet. Retry only with the preserved request key and details.' : errorMessage(error))
    }
  }
  function reviseRejectedRepair() {
    setDraft(null); setConfirmed(false); setRecoveryError('The server rejected this repair. Reload the position and review the reconciliation evidence before preparing another request.')
    mutation.reset(); void position.refetch()
  }
  return <section className="space-y-3 rounded-lg border border-amber-500/40 bg-amber-50 p-4 text-amber-950" aria-label={`Projection repair for position ${finding.positionId}`}>
    <h4 className="font-semibold">Authorized projection recovery</h4>
    {position.isPending ? <p role="status">Checking the current frozen position version…</p> : position.isError ? <p role="alert">The current position could not be checked. Reload it before preparing a repair.</p> : current?.trust !== 'FROZEN' ? <p role="status">This position is no longer frozen. Run reconciliation again before considering any recovery.</p> : <form onSubmit={event => { event.preventDefault(); submit() }} className="grid gap-3 sm:grid-cols-2">
      <p className="sm:col-span-2 text-sm">The server will rebuild this projection only if the immutable ledger and allocation history still agree. History is never rewritten. Current frozen version: {current.version}.</p>
      <Field label="Reason for projection recovery">{id => <textarea id={id} required maxLength={500} value={reason} disabled={Boolean(draft) || mutation.isPending} onChange={event => setReason(event.target.value)} className={inputClass} />}</Field>
      <Field label="Evidence reference">{id => <input id={id} required maxLength={256} value={evidenceReference} disabled={Boolean(draft) || mutation.isPending} onChange={event => setEvidenceReference(event.target.value)} className={inputClass} />}</Field>
      <label className="flex items-start gap-3 text-sm sm:col-span-2"><input type="checkbox" checked={confirmed} disabled={Boolean(draft) || mutation.isPending} onChange={event => setConfirmed(event.target.checked)} className="mt-1" />I reviewed this critical finding and authorize a projection rebuild from validated saved evidence.</label>
      <div className="flex flex-wrap gap-3 sm:col-span-2"><Button type="submit" disabled={!canSubmit}>{mutation.isPending ? 'Validating saved evidence…' : 'Rebuild frozen projection'}</Button>{draft && mutation.isError && (definitelyRejected ? <Button type="button" variant="outline" onClick={reviseRejectedRepair}>Review rejected repair</Button> : <><Button type="button" variant="outline" onClick={() => mutation.mutate(draft)}>Retry same repair</Button><Button type="button" variant="outline" onClick={() => { void recover() }}>Check saved result</Button></>)}</div>
      {draft && mutation.isError && <p role="alert" className="sm:col-span-2">{errorMessage(mutation.error)} {definitelyRejected ? 'Review the position before preparing another request.' : 'The repair may have committed.'} Request key {draft.requestId} and its reviewed details are preserved.</p>}
      {recoveryError && <p role="status" className="sm:col-span-2">{recoveryError}</p>}
      {(mutation.isSuccess || recovered) && <p role="status" className="sm:col-span-2">Projection recovery was confirmed. Run a new reconciliation to verify the position.</p>}
    </form>}
  </section>
}

function Unavailable({ title, error, retry }: { title: string, error: unknown, retry: () => void }) {
  const status = error instanceof ApiError ? error.status : undefined
  const state = status === 403 ? 'forbidden' : status === 409 ? 'conflict' : status === 503 || !status ? 'unavailable' : 'error'
  const detail = status === 401 ? 'Your session ended. Sign in again to review inventory.' : status === 403 ? 'Your current store access does not permit this request.' : status === 409 ? 'Inventory changed while this view was open. Reload the saved position before continuing.' : status === 422 ? 'The submitted values failed inventory checks. Review the fields and current stock.' : status === 503 ? 'The service is temporarily unavailable. Saved stock was not changed by this read request.' : errorMessage(error)
  return <div className="space-y-4"><StateMessage state={state} title={title} description={`${detail} ${errorMessage(error)}`} /><Button variant="outline" onClick={retry}>Reload current inventory</Button></div>
}

function signed(value: number) { return value > 0 ? `+${value}` : String(value) }
