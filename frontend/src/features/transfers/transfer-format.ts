import type { TransferStatus } from '@/api/transfers'

export const transferStatusOptions: { value: TransferStatus | '', label: string }[] = [
  { value: '', label: 'All statuses' },
  { value: 'REQUESTED', label: 'Requested' },
  { value: 'APPROVED', label: 'Approved' },
  { value: 'PICKING', label: 'Picking' },
  { value: 'PICKED', label: 'Picked, not dispatched' },
  { value: 'IN_TRANSIT', label: 'In transit' },
  { value: 'PARTIALLY_RECEIVED', label: 'Partially received' },
  { value: 'RECONCILIATION_REQUIRED', label: 'Reconciliation required' },
  { value: 'RECEIVED', label: 'Received' },
  { value: 'CLOSED_WITH_DISCREPANCY', label: 'Closed with discrepancy' },
  { value: 'REJECTED', label: 'Rejected' },
  { value: 'CANCELLED', label: 'Cancelled' },
]

export function transferStatusLabel(status: TransferStatus) {
  return transferStatusOptions.find(option => option.value === status)?.label ?? status.replaceAll('_', ' ').toLowerCase()
}

export function transferStatusClasses(status: TransferStatus) {
  switch (status) {
    case 'RECONCILIATION_REQUIRED':
    case 'CLOSED_WITH_DISCREPANCY':
      return 'border-amber-500/40 bg-amber-500/10 text-amber-800 dark:text-amber-200'
    case 'IN_TRANSIT':
    case 'PARTIALLY_RECEIVED':
    case 'PICKING':
    case 'PICKED':
      return 'border-primary/30 bg-primary/10 text-primary'
    case 'RECEIVED':
      return 'border-emerald-600/30 bg-emerald-600/10 text-emerald-800 dark:text-emerald-200'
    case 'REJECTED':
    case 'CANCELLED':
      return 'border-border bg-muted text-muted-foreground'
    default:
      return 'border-border bg-card text-foreground'
  }
}

export function formatTransferTimestamp(value: string) {
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return 'Timestamp unavailable'
  return new Intl.DateTimeFormat(undefined, {
    year: 'numeric', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit', timeZoneName: 'short',
  }).format(date)
}

export function formatTransferAge(seconds: number) {
  const days = Math.floor(seconds / 86400)
  const hours = Math.floor(seconds % 86400 / 3600)
  const minutes = Math.floor(seconds % 3600 / 60)
  if (days) return `${days}d ${hours}h`
  if (hours) return `${hours}h ${minutes}m`
  return `${Math.max(0, minutes)}m`
}
