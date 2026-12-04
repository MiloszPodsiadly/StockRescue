import userEvent from '@testing-library/user-event'
import { render, screen } from '@testing-library/react'
import { expect, it, vi } from 'vitest'
import { Field } from './form-field'
import { StateMessage } from './state-message'
import { Button } from './ui/button'

it('disables and announces a busy action while retaining its visible label', async () => {
  const onClick = vi.fn()
  const user = userEvent.setup()
  render(<Button busy onClick={onClick}>Saving changes…</Button>)

  const button = screen.getByRole('button', { name: 'Saving changes…' })
  expect(button).toBeDisabled()
  expect(button).toHaveAttribute('aria-busy', 'true')
  expect(button.className).toContain('min-h-11')
  await user.click(button)
  expect(onClick).not.toHaveBeenCalled()
})

it('associates field help and validation errors with its control', () => {
  render(
    <Field label="Password" help="Use at least 12 characters." error="This password is too short.">
      {(id, description) => <input id={id} aria-describedby={description} />}
    </Field>,
  )

  const input = screen.getByRole('textbox', { name: 'Password' })
  expect(input).toHaveAttribute('aria-invalid', 'true')
  const describedBy = input.getAttribute('aria-describedby')?.split(' ') ?? []
  expect(describedBy).toHaveLength(2)
  expect(describedBy.every(id => document.getElementById(id))).toBe(true)
  expect(screen.getByText('Use at least 12 characters.')).toHaveAttribute('id', describedBy[0])
  expect(screen.getByRole('alert')).toHaveTextContent('This password is too short.')
  expect(screen.getByRole('alert')).toHaveAttribute('id', describedBy[1])
})

it('announces loading and error states with atomic, visible status text', () => {
  const { rerender } = render(<StateMessage state="loading" title="Loading stores" description="Checking current store access." />)

  const loading = screen.getByRole('status')
  expect(loading).toHaveAttribute('aria-atomic', 'true')
  expect(loading).toHaveTextContent('Loading stores')
  expect(loading.querySelector('svg')).toHaveAttribute('aria-hidden', 'true')

  rerender(<StateMessage state="error" title="Stores unavailable" description="Try again." />)
  expect(screen.getByRole('alert')).toHaveTextContent('Stores unavailable')
  expect(screen.queryByRole('status')).not.toBeInTheDocument()
})
