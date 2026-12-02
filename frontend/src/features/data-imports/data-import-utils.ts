import type { components } from '@/api/schema'
import type { ImportDataset, ImportRunStatus } from '@/api/data-imports'

export const importDatasets: { value: ImportDataset, label: string, description: string }[] = [
  { value: 'STORES', label: 'Stores', description: 'Create or reuse store records for organization onboarding.' },
  { value: 'PRODUCTS', label: 'Products', description: 'Create or reuse canonical catalog products.' },
  { value: 'LOTS', label: 'Lots and evidence', description: 'Register lot identity, original date labels and cited evidence.' },
  { value: 'OPENING_STOCK', label: 'Physical opening count', description: 'Record an approved complete physical count for a configured onboarding store.' },
  { value: 'DAILY_SALES', label: 'Historical sales', description: 'Import dated sales observations without posting stock movements.' },
  { value: 'AVAILABILITY', label: 'Historical availability', description: 'Import dated in-stock observations without changing inventory.' },
]

export function isStoreScoped(dataset: ImportDataset) {
  return dataset === 'LOTS' || dataset === 'OPENING_STOCK' || dataset === 'DAILY_SALES' || dataset === 'AVAILABILITY'
}

export function isImportSourceInScope(sourceStoreId: string | null | undefined, dataset: ImportDataset, selectedStoreId: string) {
  if (!sourceStoreId) return true
  return isStoreScoped(dataset) && selectedStoreId !== '' && sourceStoreId === selectedStoreId
}

export function initialColumnTargets(
  headers: string[],
  mapping?: components['schemas']['ImportMapping'],
  canonicalFields: string[] = [],
) {
  const targetBySource = new Map(Object.entries(mapping?.fields ?? {}).map(([target, source]) => [source, target]))
  const ignored = new Set(mapping?.ignoredColumns ?? [])
  const canonicalByKey = new Set(canonicalFields)
  return headers.map(sourceColumn => ({
    sourceColumn,
    // Exact contract matches are convenient defaults; the operator still reviews and saves them.
    targetField: targetBySource.get(sourceColumn) ?? (canonicalByKey.has(sourceColumn) ? sourceColumn : ''),
    ignored: ignored.has(sourceColumn),
  }))
}

export function isTerminalImportStatus(status?: ImportRunStatus) {
  return status === 'COMMITTED' || status === 'RECONCILED' || status === 'DUPLICATE' || status === 'REJECTED'
    || status === 'FAILED_TERMINAL' || status === 'ABORTED'
}

export function canEditImportMapping(status?: ImportRunStatus) {
  return status === 'SCANNED' || status === 'MAPPED' || status === 'VALIDATED'
    || status === 'VALIDATED_WITH_WARNINGS' || status === 'PREVIEWED' || status === 'READY_TO_COMMIT'
}

export function isImportProcessing(status?: ImportRunStatus) {
  return status === 'VALIDATING' || status === 'COMMITTING'
}

export function statusDescription(status?: ImportRunStatus) {
  switch (status) {
    case 'UPLOADED': return 'The file is saved and awaiting structural checks.'
    case 'SCANNED': return 'The CSV structure is valid. Map its columns to the canonical fields.'
    case 'MAPPED': return 'The current mapping is saved. Run server validation to find row issues.'
    case 'VALIDATING': return 'The server is validating the current mapping.'
    case 'VALIDATED': return 'Validation found no warnings or blocking issues.'
    case 'VALIDATED_WITH_WARNINGS': return 'Validation found warnings. Review them before creating a preview.'
    case 'PREVIEWED': return 'A durable preview exists. Review its exact scope and effects.'
    case 'READY_TO_COMMIT': return 'The exact preview was confirmed and is ready for activation.'
    case 'COMMITTING': return 'Activation is in progress. Check the durable run status before retrying.'
    case 'COMMITTED': return 'The business data is committed. Event delivery is shown separately.'
    case 'RECONCILED': return 'The opening count is activated and reconciled.'
    case 'DUPLICATE': return 'Equivalent data already has a committed activation. Open the original run to review its outcome.'
    case 'REJECTED': return 'The server rejected this import. Review the saved validation result.'
    case 'FAILED_RECOVERABLE': return 'The last operation can be recovered. Check the saved run before repeating it.'
    case 'FAILED_TERMINAL': return 'This run cannot be resumed. Correct the source and upload a new file.'
    case 'ABORTED': return 'This run was safely aborted before activation.'
    default: return 'Current run status is unavailable.'
  }
}

export function formatImportKind(kind: string) {
  switch (kind) {
    case 'QUANTITY_EA': return 'Exact whole units (EA); fractions and rounding are rejected.'
    case 'DATE': return 'ISO 8601 calendar date; no timezone or precision is inferred.'
    case 'TIME_ZONE': return 'IANA time zone identifier.'
    case 'DATE_LABEL': return 'Original date label exactly as recorded on the package.'
    case 'DATE_PRECISION': return 'Explicit label precision; it is never guessed.'
    case 'IDENTIFIER': return 'Stable source identity; duplicate meanings are not merged.'
    default: return kind.replaceAll('_', ' ').toLowerCase()
  }
}

export function readManifestFacts(manifestJson?: string): [string, string][] {
  if (!manifestJson) return []
  try {
    const manifest: unknown = JSON.parse(manifestJson)
    if (!record(manifest)) return []
    const facts: [string, string][] = []
    const scope = manifest.scope
    const effects = manifest.plannedEffects
    const totals = manifest.totals
    const opening = manifest.openingCountEvidence
    if (record(scope)) {
      facts.push(['Dataset', text(scope.dataset)])
      facts.push(['Store scope', text(scope.storeId)])
      facts.push(['Source', text(scope.sourceId)])
    }
    if (record(totals)) {
      facts.push(['Rows in manifest', text(totals.records)])
      if ('quantityEa' in totals) facts.push(['Total quantity (EA)', text(totals.quantityEa)])
    }
    if (record(effects)) {
      facts.push(['Planned creates', text(effects.creates)])
      facts.push(['Planned reuses', text(effects.reuses)])
      facts.push(['Historical observations', text(effects.historicalObservations)])
      facts.push(['Opening balances', text(effects.openingBalances)])
    }
    if (record(opening)) {
      facts.push(['Count evidence', `${text(opening.sourceDocumentType)} · ${text(opening.sourceDocumentReference)}`])
      facts.push(['Cutover instant', text(opening.cutoverAt)])
      facts.push(['Physical positions', text(opening.declaredPositions)])
      facts.push(['Physical units (EA)', text(opening.declaredPhysicalUnits)])
    }
    return facts
  } catch {
    return []
  }
}

function record(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function text(value: unknown) {
  if (typeof value === 'string' || typeof value === 'number') return String(value)
  if (value === null) return 'Organization-wide'
  return 'Not supplied'
}
