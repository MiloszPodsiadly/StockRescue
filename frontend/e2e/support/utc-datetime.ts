/** Formats a UTC instant for datetime-local at whole-second precision; milliseconds are intentionally discarded. */
export function utcDateTimeLocalValue(instant: Date): string {
  const value = instant.toISOString().slice(0, 19)
  return value.endsWith(':00') ? value.slice(0, 16) : value
}
