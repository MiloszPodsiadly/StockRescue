import { expect, test } from '@playwright/test'
import { utcDateTimeLocalValue } from './support/utc-datetime'

test('native UTC datetime entry accepts canonical zero and nonzero seconds', async ({ browser }) => {
  const context = await browser.newContext({ timezoneId: 'America/Los_Angeles' })
  try {
    const page = await context.newPage()
    await page.setContent('<label for="effective">Effective time (UTC)</label><input id="effective" type="datetime-local" step="1">')
    const input = page.getByLabel('Effective time (UTC)', { exact: true })
    const zeroSeconds = new Date('2026-12-05T17:26:00.000Z')
    const legacyValue = zeroSeconds.toISOString().slice(0, 19)
    let legacyFillError: unknown
    try {
      await input.fill(legacyValue)
    } catch (error) {
      legacyFillError = error
    }

    const canonicalZeroSeconds = utcDateTimeLocalValue(zeroSeconds)
    if (legacyFillError) {
      expect(String(legacyFillError)).toContain('Malformed value')
      expect(await input.inputValue()).toBe(canonicalZeroSeconds)
      console.log('Pinned Playwright reproduces the noncanonical zero-second fill failure.')
    } else {
      await expect(input).toHaveValue(canonicalZeroSeconds)
      console.log('Playwright accepted and normalized the legacy zero-second value.')
    }

    for (const instant of [
      zeroSeconds,
      new Date('2026-12-05T17:26:01.000Z'),
      new Date('2026-12-05T17:26:59.000Z'),
    ]) {
      const value = utcDateTimeLocalValue(instant)
      await input.fill(value)
      await expect(input).toHaveValue(value)
      const submittedUtcInstant = await input.evaluate(element => new Date(`${(element as HTMLInputElement).value}Z`).toISOString())
      expect(submittedUtcInstant).toBe(instant.toISOString())
    }
  } finally {
    await context.close()
  }
})
