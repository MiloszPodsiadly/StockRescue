import { render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { JourneyDemo } from './journey-demo'

describe('illustrative store-to-store journey', () => {
  it('conserves sample quantities across every stage and resets without changing live stock', async () => {
    const user = userEvent.setup()
    render(<JourneyDemo />)

    const demo = screen.getByRole('region', { name: 'A crate between two stores' })
    const balance = within(demo).getByRole('group', { name: 'Illustrative stock balance' })
    const quantities = () => within(balance).getAllByText(/^\d+$/).map(value => Number(value.textContent))
    const expectBalance = (expected: number[]) => {
      expect(quantities()).toEqual(expected)
      expect(quantities().reduce((total, quantity) => total + quantity, 0)).toBe(140)
      expect(within(balance).getByText('140 units')).toBeVisible()
    }

    expect(within(demo).getByRole('heading', { name: 'Discover' })).toBeVisible()
    expect(within(demo).getByRole('group', { name: 'Journey demonstration controls' })).toBeVisible()
    expectBalance([120, 0, 20])
    expect(within(demo).getByRole('button', { name: 'Previous' })).toBeDisabled()

    await user.click(within(demo).getByRole('button', { name: 'Next' }))
    expect(within(demo).getByRole('heading', { name: 'Review' })).toBeVisible()
    expectBalance([120, 0, 20])
    expect(within(demo).getByRole('status')).toHaveTextContent(/approval is a separate operation/i)

    await user.click(within(demo).getByRole('button', { name: 'Next' }))
    expect(within(demo).getByRole('heading', { name: 'Dispatch' })).toBeVisible()
    expectBalance([60, 60, 20])

    await user.click(within(demo).getByRole('button', { name: 'Next' }))
    expect(within(demo).getByRole('heading', { name: 'Receive' })).toBeVisible()
    expectBalance([60, 0, 80])
    expect(within(demo).getByRole('button', { name: 'Next' })).toBeDisabled()
    expect(within(demo).getByRole('status')).toHaveTextContent(/receipt is a separate operation/i)

    await user.click(within(demo).getByRole('button', { name: 'Previous' }))
    expect(within(demo).getByRole('heading', { name: 'Dispatch' })).toBeVisible()
    await user.click(within(demo).getByRole('button', { name: 'Reset demo' }))
    expect(within(demo).getByRole('heading', { name: 'Discover' })).toBeVisible()
    expectBalance([120, 0, 20])
  })

  it('uses the accessible SVG illustration without a WebGL canvas', () => {
    const { container } = render(<JourneyDemo />)

    expect(screen.getByRole('img', { name: /Example transfer between North Market and Riverside Market/ })).toBeVisible()
    expect(container.querySelector('canvas')).not.toBeInTheDocument()
    expect(screen.getByText('Sample data · local only · no inventory changes')).toBeVisible()
  })
})
