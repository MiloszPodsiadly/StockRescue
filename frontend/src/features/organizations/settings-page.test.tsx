import { render, screen, within } from '@testing-library/react'
import { beforeEach, expect, it, vi } from 'vitest'
import { SettingsPage } from './settings-page'

const state = vi.hoisted(() => ({ organization: { id: 'org-1', name: 'North Market', role: 'ORG_ADMIN' as 'ORG_ADMIN' | 'MEMBER' } }))

vi.mock('@tanstack/react-router', () => ({ useParams: () => ({ organizationId: state.organization.id }) }))
vi.mock('./organization-page', async () => {
  const React = await import('react')
  return { OrganizationPage: ({ children }: { children: React.ReactNode }) => React.createElement(React.Fragment, null, children) }
})
vi.mock('./organization-context', () => ({ useOrganization: () => state.organization }))
vi.mock('@/components/app-link', () => ({ AppLink: ({ href, children, ...props }: React.ComponentProps<'a'>) => <a href={href} {...props}>{children}</a> }))

beforeEach(() => { state.organization.role = 'ORG_ADMIN' })

it('groups workspace and organization administration settings by function', () => {
  render(<SettingsPage />)

  const workspace = screen.getByRole('region', { name: 'Workspace operations' })
  const administration = screen.getByRole('region', { name: 'Organization administration' })
  expect(within(workspace).getByRole('link', { name: 'Product catalog and provenance' })).toHaveAttribute('href', '/organizations/org-1/catalog')
  expect(within(administration).getByRole('link', { name: 'Team access' })).toHaveAttribute('href', '/organizations/org-1/members')
  expect(screen.getByRole('region', { name: 'Personal account' })).toBeInTheDocument()
})

it('does not show organization administration links to a member', () => {
  state.organization.role = 'MEMBER'
  render(<SettingsPage />)

  expect(screen.queryByRole('region', { name: 'Organization administration' })).not.toBeInTheDocument()
  expect(screen.queryByRole('link', { name: 'Team access' })).not.toBeInTheDocument()
  expect(screen.getByRole('link', { name: 'Your account' })).toHaveAttribute('href', '/account')
})
