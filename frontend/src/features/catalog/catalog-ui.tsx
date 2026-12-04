import type { ReactNode } from 'react'
import { Button } from '@/components/ui/button'
import { errorMessage } from '@/api/client'
import type { ManufacturerLot } from '@/api/lots'
import type { components } from '@/api/schema'

type DateValidationReason = ManufacturerLot['dateMarking']['validationReasons'][number]
const dateValidationMessages: Record<DateValidationReason, string> = {
  MISSING_LABEL: 'No original date label was supplied.', UNKNOWN_TYPE: 'The type of date marking needs review.',
  UNKNOWN_PRECISION: 'The label precision needs review.', MISSING_PROVENANCE: 'The observation source is missing.',
  MISSING_REFERENCE: 'Add a reference to the document or image containing the label.',
  USE_BY_REQUIRES_DAY: 'A use-by marking requires an explicit day.',
  BEST_BEFORE_END_REQUIRES_PERIOD: 'A best-before-end label uses month or year precision; a recorded day is incomplete.',
  UNRECOGNIZED_FORMAT: 'The label format is ambiguous; review the original evidence.', NONEXISTENT_DATE: 'The recorded date is not a real calendar date.',
}

export function QueryNotice({ title, error, reload }: { title: string, error?: unknown, reload: () => void }) {
  return <div className="catalog-query-notice space-y-3 rounded-xl border border-border p-5"><p role={error ? 'alert' : 'status'}>{title}{error ? ` ${errorMessage(error)}` : ''}</p><Button variant="outline" onClick={reload}>Reload saved data</Button></div>
}
export function Pager({ offset, hasMore, onChange, label, size = 25, count }: { offset: number, hasMore: boolean, onChange: (offset: number) => void, label: string, size?: number, count?: number }) {
  return <nav aria-label={`${label} pages`} className="catalog-pagination">
    {count !== undefined && <span role="status">{count === 0 ? `No ${label} on this page` : `Showing ${offset + 1}–${offset + count} ${label}${hasMore ? ' · more available' : ''}`}</span>}
    <Button type="button" variant="outline" disabled={offset === 0} onClick={() => { onChange(Math.max(0, offset - size)) }}>Previous {label}</Button><Button type="button" variant="outline" disabled={!hasMore} onClick={() => { onChange(offset + size) }}>Next {label}</Button></nav>
}
export function Facts({ values }: { values: [string, ReactNode][] }) {
  return <dl className="catalog-facts grid min-w-0 gap-5 rounded-xl border border-border p-5 sm:grid-cols-2">{values.map(([label, value]) => <div key={label} className="min-w-0"><dt className="text-sm text-muted-foreground">{label}</dt><dd className="mt-2 break-words [overflow-wrap:anywhere]">{value ?? 'Unknown'}</dd></div>)}</dl>
}
export function Provenance({ value }: { value: components['schemas']['CatalogProvenanceResponse'] | null }) {
  return value ? <span className="catalog-provenance break-words [overflow-wrap:anywhere]">{value.source} · {value.reference ?? 'Reference not supplied'}</span> : <span className="catalog-provenance-unavailable">Source not supplied</span>
}
export function DateMarking({ value }: { value: ManufacturerLot['dateMarking'] }) {
  return <section aria-label="Original date marking" className="catalog-date-marking space-y-4"><header><p className="editorial-eyebrow"><span aria-hidden="true" />Observed label</p><h3 className="text-xl font-semibold">Original date marking</h3></header><Facts values={[
    ['Label exactly as recorded', value.labeledValue === null ? 'Not supplied' : <span className="whitespace-pre-wrap">{value.labeledValue === '' ? '(empty label)' : value.labeledValue}</span>],
    ['Date marking type', value.type], ['Label precision', value.precision], ['Label evidence', <Provenance value={value.provenance} />],
    ['Label validation', value.validationStatus], ['Policy-derived cutoff', value.normalizedCutoff ?? 'No verified normalization'],
  ]} />{value.validationReasons.length > 0 && <ul className="catalog-date-validation list-inside list-disc text-sm">{value.validationReasons.map(reason => <li key={reason}>{dateValidationMessages[reason]}</li>)}</ul>}<p className="catalog-date-guidance text-sm text-muted-foreground">Label validation describes the recorded evidence. Food-safety approval requires a separate review.</p></section>
}
