import { describe, expect, it } from 'vitest'
import type { components } from '@/api/schema'
import {
  canEditImportMapping, formatImportKind, initialColumnTargets, isImportProcessing,
  isImportSourceInScope, isStoreScoped, isTerminalImportStatus, readManifestFacts,
} from './data-import-utils'

describe('data import workspace rules', () => {
  it('suggests only exact schema header matches and preserves a saved explicit mapping', () => {
    expect(initialColumnTargets(['sku', 'product code', 'memo'], undefined, ['sku', 'name']))
      .toEqual([
        { sourceColumn: 'sku', targetField: 'sku', ignored: false },
        { sourceColumn: 'product code', targetField: '', ignored: false },
        { sourceColumn: 'memo', targetField: '', ignored: false },
      ])

    const saved: components['schemas']['ImportMapping'] = {
      fields: { sku: 'product code', name: 'description' },
      ignoredColumns: ['legacy note'], dateFormat: 'NONE', quantityFormat: 'NONE',
    }
    expect(initialColumnTargets(['product code', 'description', 'legacy note'], saved, ['sku', 'name']))
      .toEqual([
        { sourceColumn: 'product code', targetField: 'sku', ignored: false },
        { sourceColumn: 'description', targetField: 'name', ignored: false },
        { sourceColumn: 'legacy note', targetField: '', ignored: true },
      ])
  })

  it('keeps store scope and run recovery actions tied to explicit states', () => {
    expect(isStoreScoped('STORES')).toBe(false)
    expect(isStoreScoped('PRODUCTS')).toBe(false)
    for (const dataset of ['LOTS', 'OPENING_STOCK', 'DAILY_SALES', 'AVAILABILITY'] as const) {
      expect(isStoreScoped(dataset)).toBe(true)
    }
    expect(isImportSourceInScope(null, 'OPENING_STOCK', 'store-1')).toBe(true)
    expect(isImportSourceInScope('store-1', 'OPENING_STOCK', 'store-1')).toBe(true)
    expect(isImportSourceInScope('store-2', 'OPENING_STOCK', 'store-1')).toBe(false)
    expect(isImportSourceInScope('store-1', 'PRODUCTS', '')).toBe(false)
    expect(isImportProcessing('VALIDATING')).toBe(true)
    expect(isImportProcessing('COMMITTING')).toBe(true)
    expect(isImportProcessing('FAILED_RECOVERABLE')).toBe(false)
    expect(canEditImportMapping('READY_TO_COMMIT')).toBe(true)
    expect(canEditImportMapping('COMMITTED')).toBe(false)
    expect(isTerminalImportStatus('ABORTED')).toBe(true)
    expect(isTerminalImportStatus('DUPLICATE')).toBe(true)
    expect(isTerminalImportStatus('FAILED_RECOVERABLE')).toBe(false)
  })

  it('parses only safe, known manifest facts and preserves explicit field hints', () => {
    expect(readManifestFacts(JSON.stringify({
      scope: { dataset: 'OPENING_STOCK', storeId: null, sourceId: 'source-1' },
      totals: { records: 2, quantityEa: 7 },
      plannedEffects: { creates: 1, reuses: 1, historicalObservations: 0, openingBalances: 2 },
      openingCountEvidence: { sourceDocumentType: 'COUNT_SHEET', sourceDocumentReference: 'sheet-4',
        cutoverAt: '2026-11-20T09:00:00+01:00', declaredPositions: 2, declaredPhysicalUnits: 7 },
      internalCredential: 'must not be rendered',
    }))).toEqual(expect.arrayContaining([
      ['Dataset', 'OPENING_STOCK'],
      ['Store scope', 'Organization-wide'],
      ['Total quantity (EA)', '7'],
      ['Count evidence', 'COUNT_SHEET · sheet-4'],
      ['Cutover instant', '2026-11-20T09:00:00+01:00'],
    ]))
    const facts = readManifestFacts('{not json')
    expect(facts).toEqual([])
    expect(formatImportKind('QUANTITY_EA')).toContain('fractions and rounding are rejected')
  })
})
