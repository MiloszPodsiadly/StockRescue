import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const stylesheet = readFileSync(resolve(process.cwd(), 'src/index.css'), 'utf8')

function colorToken(name: string) {
  const match = stylesheet.match(new RegExp(`--${name}:\\s*(#[0-9a-fA-F]{6})\\s*;`))
  if (!match) throw new Error(`Missing hexadecimal design token: ${name}`)
  return match[1]!
}

function luminance(color: string) {
  const [red, green, blue] = color.slice(1).match(/.{2}/g)!.map(channel => {
    const value = Number.parseInt(channel, 16) / 255
    return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4
  })
  return 0.2126 * red! + 0.7152 * green! + 0.0722 * blue!
}

function contrast(foreground: string, background: string) {
  const [lighter, darker] = [luminance(foreground), luminance(background)].sort((left, right) => right - left)
  return (lighter! + 0.05) / (darker! + 0.05)
}

describe('semantic design tokens', () => {
  it.each([
    ['interactive action label', 'interactive-primary-foreground', 'interactive-primary', 4.5],
    ['muted copy on cream', 'foreground-muted', 'brand-cream', 4.5],
    ['large brand headline on cream', 'brand-green', 'brand-cream', 3],
    ['dark forest on lime', 'brand-deep', 'brand-lime', 4.5],
    ['dark forest on orange', 'brand-deep', 'brand-orange', 4.5],
    ['focus ring on cream', 'focus-ring', 'brand-cream', 3],
    ['warning status on cream', 'status-warning', 'brand-cream', 4.5],
    ['error status on cream', 'status-error', 'brand-cream', 4.5],
    ['success status on cream', 'status-success', 'brand-cream', 4.5],
    ['information status on cream', 'status-info', 'brand-cream', 4.5],
    ['neutral status on cream', 'status-neutral', 'brand-cream', 4.5],
    ['disabled label on disabled surface', 'disabled-foreground', 'disabled-background', 4.5],
  ] as const)('meets contrast for %s', (_label, foreground, background, minimum) => {
    expect(contrast(colorToken(foreground), colorToken(background))).toBeGreaterThanOrEqual(minimum)
  })

  it('uses the darker interactive green because the brand green is too light for small white labels', () => {
    expect(contrast('#FFFFFF', colorToken('brand-green'))).toBeLessThan(4.5)
    expect(contrast(colorToken('interactive-primary-foreground'), colorToken('interactive-primary'))).toBeGreaterThanOrEqual(4.5)
  })

  it('maps semantic tokens to Tailwind while preserving existing compatibility colors', () => {
    for (const token of ['background', 'foreground', 'card', 'primary', 'primary-foreground', 'muted-foreground', 'border', 'ring']) {
      expect(stylesheet).toContain(`--color-${token}: var(`)
    }
    expect(stylesheet).toContain('--color-status-warning: var(--status-warning)')
    expect(stylesheet).toContain('--color-disabled-foreground: var(--disabled-foreground)')
    expect(stylesheet).toContain('--spacing: var(--space-unit)')
    expect(stylesheet).toContain('--font-sans: var(--font-family-ui)')
    expect(stylesheet).toContain('--font-display: var(--font-family-display)')
    expect(stylesheet).toContain('--radius-xl: var(--radius-panel)')
    expect(stylesheet).toContain('--shadow-card: var(--elevation-card)')
    expect(stylesheet).toContain('--duration-fast: var(--motion-duration-fast)')
  })

  it('provides reduced-motion, forced-colors, and narrow-screen rules', () => {
    expect(stylesheet).toContain('@media (prefers-reduced-motion: reduce)')
    expect(stylesheet).toContain('@media (forced-colors: active)')
    expect(stylesheet).toContain('@media (max-width: 360px)')
  })
})
