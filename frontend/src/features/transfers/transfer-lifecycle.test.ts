import { expect, it } from 'vitest'
import type { Transfer, TransferCustodyMovement } from '@/api/transfers'
import { transferLifecycle } from './transfer-lifecycle'

function fixture(status: Transfer['status']): Transfer {
  return {
    id: 'transfer-1', sourceStoreId: 'source', destinationStoreId: 'destination',
    createdAt: '2026-11-20T10:00:00Z', updatedAt: '2026-11-20T12:00:00Z', version: 4,
    lineCount: 1, outstandingQuantity: 2, status, canCancel: false,
    lines: [{ id: 'line-1', lineNumber: 1, sourcePositionId: 'position-1', destinationLocationId: 'location-1',
      productId: 'product-1', lotId: 'lot-1', sku: 'SKU-1', lotCode: 'LOT-1', requestedQuantity: 5, unit: 'EA',
      expectedSourceVersion: 3, picked: true, reservationAllocationId: null,
      quantities: status === 'PICKED'
        ? { dispatched: 0, physicallyReceived: 0, confirmedLoss: 0, physicallyReturned: 0, outstanding: 5 }
        : status === 'CANCELLED'
          ? { dispatched: 0, physicallyReceived: 0, confirmedLoss: 0, physicallyReturned: 0, outstanding: 0 }
          : { dispatched: 5, physicallyReceived: 3, confirmedLoss: 0, physicallyReturned: 0, outstanding: 2 } }],
  } as Transfer
}

it('keeps picked stock distinct from dispatched and preserves the partial receipt quantities', () => {
  const stages = transferLifecycle(fixture('PICKED'), [])
  expect(stages.find(stage => stage.key === 'dispatch')).toMatchObject({ state: 'current', detail: 'The server reports picked stock that has not been dispatched.' })
  expect(stages.find(stage => stage.key === 'receipt')).toMatchObject({ state: 'upcoming', detail: 'Receipt follows a physical dispatch.' })

  const partial = transferLifecycle(fixture('PARTIALLY_RECEIVED'), [])
  expect(partial.find(stage => stage.key === 'receipt')).toMatchObject({
    state: 'current', detail: '1 of 1 line has recorded physical receipts; outstanding quantities remain on the lines below.',
  })
})

it('uses actual custody timestamps for physical movements and the server status for reconciliation', () => {
  const movement = { id: 'movement-1', lineId: 'line-1', version: 1, type: 'DISPATCH', commandId: 'command-1',
    actorId: 'actor-1', quantity: 5, outstandingBefore: 0, outstandingAfter: 5, stockStoreId: 'source',
    stockMovementId: 'stock-1', stockPositionId: 'position-1', reason: 'dispatch', evidenceReference: 'dispatch:1',
    physicalEventAt: '2026-11-20T11:30:00Z', recordedAt: '2026-11-20T11:35:00Z' } as TransferCustodyMovement
  const stages = transferLifecycle(fixture('RECONCILIATION_REQUIRED'), [movement])
  expect(stages.find(stage => stage.key === 'dispatch')).toMatchObject({
    state: 'recorded', timestamp: '2026-11-20T11:30:00Z', timestampLabel: 'Physical event',
  })
  expect(stages.find(stage => stage.key === 'reconciliation')?.state).toBe('current')
})

it('keeps confirmed loss and physical return quantities distinct from destination receipt', () => {
  const transfer = fixture('CLOSED_WITH_DISCREPANCY')
  transfer.outstandingQuantity = 0
  transfer.lines[0]!.quantities = { dispatched: 5, physicallyReceived: 0, confirmedLoss: 2, physicallyReturned: 3, outstanding: 0 }
  const receipt = transferLifecycle(transfer, []).find(stage => stage.key === 'receipt')
  expect(receipt).toMatchObject({ state: 'recorded', detail: 'No destination receipt quantity is reported; 1 line include confirmed loss; 1 line include a confirmed physical return. Exact quantities remain on each line below.' })
})

it('does not infer review history for a cancelled transfer', () => {
  const stages = transferLifecycle(fixture('CANCELLED'), [])
  expect(stages.find(stage => stage.key === 'review')?.state).toBe('unknown')
  expect(stages.find(stage => stage.key === 'dispatch')?.state).toBe('unknown')
})
