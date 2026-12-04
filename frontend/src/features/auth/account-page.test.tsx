import type { ReactNode } from 'react'
import { afterEach, expect, it, vi } from 'vitest'
import { cleanup, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { AccountPage } from './account-page'

vi.mock('./workspace', () => ({
  Workspace: ({ children }: { children: (account: { id: string, email: string, createdAt: string }, onSignOut: () => void) => ReactNode }) => children({
    id: 'account-reference-123', email: 'operator@example.test', createdAt: '2026-10-30T00:00:00Z',
  }, () => {}),
}))
vi.mock('@/components/workspace-frame', () => ({
  WorkspaceFrame: ({ children }: { children: ReactNode }) => <main>{children}</main>,
}))
vi.mock('../organizations/organization-workspace', () => ({ OrganizationWorkspace: () => null }))

const clipboardDescriptor = Object.getOwnPropertyDescriptor(navigator, 'clipboard')

afterEach(() => {
  cleanup()
  if (clipboardDescriptor) Object.defineProperty(navigator, 'clipboard', clipboardDescriptor)
  else Reflect.deleteProperty(navigator, 'clipboard')
})

it('copies the account reference while keeping the reference visible for verification', async () => {
  const user = userEvent.setup()
  const writeText = vi.fn().mockResolvedValue(undefined)
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText } })
  render(<AccountPage />)

  expect(screen.getByText('account-reference-123')).toHaveAttribute('data-account-reference')
  await user.click(screen.getByRole('button', { name: 'Copy reference' }))

  expect(writeText).toHaveBeenCalledWith('account-reference-123')
  expect(await screen.findByRole('status')).toHaveTextContent('Account reference copied.')
})

it('keeps the account reference selectable when clipboard copy is unavailable', () => {
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: undefined })
  render(<AccountPage />)

  expect(screen.getByText('account-reference-123')).toHaveAttribute('data-account-reference')
  expect(screen.queryByRole('button', { name: 'Copy reference' })).not.toBeInTheDocument()
})

it('explains when the browser refuses to copy the account reference', async () => {
  const user = userEvent.setup()
  Object.defineProperty(navigator, 'clipboard', { configurable: true, value: { writeText: vi.fn().mockRejectedValue(new Error('Clipboard permission denied')) } })
  render(<AccountPage />)

  await user.click(screen.getByRole('button', { name: 'Copy reference' }))

  expect(await screen.findByRole('status')).toHaveTextContent('Copy failed. Select and copy the reference manually.')
  expect(screen.getByText('account-reference-123')).toBeInTheDocument()
})
