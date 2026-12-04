import type { Transfer, TransferCustodyMovement } from '@/api/transfers'

export type TransferMilestoneState = 'recorded' | 'current' | 'upcoming' | 'not-applicable' | 'unknown'

export type TransferMilestone = {
  key: 'request' | 'review' | 'pick' | 'dispatch' | 'receipt' | 'reconciliation'
  label: string
  state: TransferMilestoneState
  detail: string
  timestamp?: string
  timestampLabel?: string
}

export function transferLifecycle(transfer: Transfer, custody: TransferCustodyMovement[]): TransferMilestone[] {
  const { status, lines } = transfer
  const pickedLines = lines.filter(line => line.picked).length
  const receivedLines = lines.filter(line => (line.quantities.physicallyReceived ?? 0) > 0)
  const confirmedLossLines = lines.filter(line => (line.quantities.confirmedLoss ?? 0) > 0)
  const returnedLines = lines.filter(line => (line.quantities.physicallyReturned ?? 0) > 0)
  const dispatchRecords = custody.filter(movement => movement.type === 'DISPATCH')
  const receiptRecords = custody.filter(movement => movement.type === 'RECEIPT')
  const latestDispatch = [...dispatchRecords].sort((left, right) =>
    (right.physicalEventAt ?? right.recordedAt).localeCompare(left.physicalEventAt ?? left.recordedAt))[0]
  const latestReceipt = [...receiptRecords].sort((left, right) =>
    (right.physicalEventAt ?? right.recordedAt).localeCompare(left.physicalEventAt ?? left.recordedAt))[0]
  const hasDispatchStatus = ['IN_TRANSIT', 'PARTIALLY_RECEIVED', 'RECONCILIATION_REQUIRED', 'RECEIVED', 'CLOSED_WITH_DISCREPANCY'].includes(status)
  const endedBeforeMovement = status === 'REJECTED'
  const cancellation = status === 'CANCELLED'

  const review: TransferMilestone = status === 'REQUESTED'
    ? { key: 'review', label: 'Review and reserve', state: 'current', detail: 'The server reports that this request is awaiting a decision.' }
    : status === 'REJECTED'
      ? { key: 'review', label: 'Review and reserve', state: 'recorded', detail: 'The server reports that the request was rejected; no reservation is shown.' }
      : cancellation
        ? { key: 'review', label: 'Review and reserve', state: 'unknown', detail: 'The current status does not show whether a review happened before cancellation.' }
        : { key: 'review', label: 'Review and reserve', state: 'recorded', detail: 'The current server status confirms approval and reservation.' }

  const pick: TransferMilestone = status === 'PICKING'
    ? { key: 'pick', label: 'Physical pick', state: 'current', detail: `${pickedLines} of ${lines.length} lines are marked picked by the server.` }
    : ['PICKED', 'IN_TRANSIT', 'PARTIALLY_RECEIVED', 'RECONCILIATION_REQUIRED', 'RECEIVED', 'CLOSED_WITH_DISCREPANCY'].includes(status)
      ? { key: 'pick', label: 'Physical pick', state: 'recorded', detail: `${pickedLines} of ${lines.length} lines are marked picked by the server.` }
      : status === 'CANCELLED' && pickedLines > 0
        ? { key: 'pick', label: 'Physical pick', state: 'recorded', detail: `${pickedLines} line${pickedLines === 1 ? '' : 's'} remain marked picked in the server response.` }
        : status === 'CANCELLED'
          ? { key: 'pick', label: 'Physical pick', state: 'unknown', detail: 'The current status does not show whether goods were picked before cancellation.' }
          : endedBeforeMovement
            ? { key: 'pick', label: 'Physical pick', state: 'not-applicable', detail: 'The request ended before picking.' }
            : { key: 'pick', label: 'Physical pick', state: 'upcoming', detail: 'No line is marked picked yet.' }

  const dispatch: TransferMilestone = latestDispatch
    ? { key: 'dispatch', label: 'Dispatch', state: 'recorded', detail: `${dispatchRecords.length} dispatch movement${dispatchRecords.length === 1 ? '' : 's'} are present in custody history; latest event shown.`,
      timestamp: latestDispatch.physicalEventAt ?? latestDispatch.recordedAt, timestampLabel: latestDispatch.physicalEventAt ? 'Physical event' : 'Recorded at' }
    : hasDispatchStatus
      ? { key: 'dispatch', label: 'Dispatch', state: 'recorded', detail: 'The current server status confirms dispatch; no dispatch timestamp is available in the loaded custody entries.' }
      : status === 'PICKED'
        ? { key: 'dispatch', label: 'Dispatch', state: 'current', detail: 'The server reports picked stock that has not been dispatched.' }
        : endedBeforeMovement
          ? { key: 'dispatch', label: 'Dispatch', state: 'not-applicable', detail: 'The request was rejected before dispatch.' }
          : cancellation
            ? { key: 'dispatch', label: 'Dispatch', state: 'unknown', detail: 'No dispatch movement is present in the loaded custody entries.' }
            : { key: 'dispatch', label: 'Dispatch', state: 'upcoming', detail: 'No dispatch is reported by the current transfer status.' }

  const receipt: TransferMilestone = receivedLines.length > 0
    ? { key: 'receipt', label: 'Physical receipt', state: transfer.outstandingQuantity > 0 ? 'current' : 'recorded',
      detail: `${receivedLines.length} of ${lines.length} ${lines.length === 1 ? 'line has' : 'lines have'} recorded physical receipts${transfer.outstandingQuantity > 0 ? '; outstanding quantities remain on the lines below' : ''}.`,
      ...(latestReceipt && { timestamp: latestReceipt.physicalEventAt ?? latestReceipt.recordedAt,
        timestampLabel: latestReceipt.physicalEventAt ? 'Physical event' : 'Recorded at' }) }
    : confirmedLossLines.length > 0 || returnedLines.length > 0
      ? { key: 'receipt', label: 'Physical receipt', state: transfer.outstandingQuantity > 0 ? 'current' : 'recorded',
        detail: `No destination receipt quantity is reported${confirmedLossLines.length > 0 ? `; ${confirmedLossLines.length} line${confirmedLossLines.length === 1 ? '' : 's'} include confirmed loss` : ''}${returnedLines.length > 0 ? `; ${returnedLines.length} line${returnedLines.length === 1 ? '' : 's'} include a confirmed physical return` : ''}. Exact quantities remain on each line below.` }
    : cancellation || endedBeforeMovement
      ? { key: 'receipt', label: 'Physical receipt', state: 'not-applicable', detail: 'No physically received quantity is reported for this ended request.' }
      : hasDispatchStatus
        ? { key: 'receipt', label: 'Physical receipt', state: 'current', detail: 'No physically received quantity is reported yet.' }
        : { key: 'receipt', label: 'Physical receipt', state: 'upcoming', detail: 'Receipt follows a physical dispatch.' }

  const reconciliation: TransferMilestone = status === 'RECONCILIATION_REQUIRED'
    ? { key: 'reconciliation', label: 'Reconciliation', state: 'current', detail: 'The server requires reconciliation; available actions depend on current capabilities.' }
    : status === 'CLOSED_WITH_DISCREPANCY'
      ? { key: 'reconciliation', label: 'Reconciliation', state: 'recorded', detail: 'The server reports that the transfer was closed with a discrepancy.' }
      : status === 'RECEIVED'
        ? { key: 'reconciliation', label: 'Reconciliation', state: 'recorded', detail: 'The server reports receipt as the final transfer status.' }
        : endedBeforeMovement || cancellation
          ? { key: 'reconciliation', label: 'Reconciliation', state: 'not-applicable', detail: 'No reconciliation state is reported for this ended transfer.' }
          : { key: 'reconciliation', label: 'Reconciliation', state: 'upcoming', detail: 'The current server status does not require final reconciliation.' }

  return [
    { key: 'request', label: 'Request', state: 'recorded', detail: 'Transfer request created.', timestamp: transfer.createdAt, timestampLabel: 'Submitted' },
    review,
    pick,
    dispatch,
    receipt,
    reconciliation,
  ]
}
