import { expect, it } from 'vitest'
import { utcDateTimeLocalValue } from '../../e2e/support/utc-datetime'

it.each([
  ['2026-12-05T17:26:00.000Z', '2026-12-05T17:26'],
  ['2026-12-05T17:26:01.000Z', '2026-12-05T17:26:01'],
  ['2026-12-05T17:26:59.000Z', '2026-12-05T17:26:59'],
  ['2027-01-01T00:00:00.000Z', '2027-01-01T00:00'],
])('formats %s as the canonical datetime-local value %s', (instant, expected) => {
  expect(utcDateTimeLocalValue(new Date(instant))).toBe(expected)
})

it('discards milliseconds at the documented whole-second precision', () => {
  expect(utcDateTimeLocalValue(new Date('2026-12-31T23:59:59.999Z'))).toBe('2026-12-31T23:59:59')
})
