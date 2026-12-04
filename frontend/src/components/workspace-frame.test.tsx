import type { AnchorHTMLAttributes, ReactNode } from 'react'
import { act, cleanup, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { afterEach, expect, it, vi } from 'vitest'
import { WorkspaceFrame } from './workspace-frame'

const routerState = vi.hoisted(() => {
  const route = { pathname: '', listeners: [] as (() => void)[] }
  const router = { history: { subscribe(listener: () => void) {
    route.listeners.push(listener)
    return () => { route.listeners = route.listeners.filter(callback => callback !== listener) }
  } } }
  return { route, router }
})

vi.mock('@tanstack/react-router', () => ({
  useRouterState: ({ select }: { select: (state: { location: { pathname: string } }) => unknown }) =>
    select({ location: { pathname: routerState.route.pathname } }),
  useRouter: () => routerState.router,
}))

vi.mock('./app-link', () => ({
  AppLink: ({ href, children, ...props }: { href: string, children: ReactNode } & Omit<AnchorHTMLAttributes<HTMLAnchorElement>, 'href'>) =>
    <a href={href} {...props}>{children}</a>,
}))

afterEach(() => {
  cleanup()
  routerState.route.pathname = ''
  routerState.route.listeners = []
})

function renderAt(pathname: string, administrator = true, dataImports = false, storeContext?: { id: string, canReadStore: boolean, canReadInventory: boolean }) {
  routerState.route.pathname = pathname
  return render(<WorkspaceFrame organizationId="org" organizationName="Cooperative A" administrator={administrator} dataImports={dataImports} storeContext={storeContext}><span>{String(administrator)}</span></WorkspaceFrame>)
}

function currentNavigationLabels() {
  return screen.getAllByRole('link').filter(link => link.getAttribute('aria-current') === 'page').map(link => link.textContent)
}

it.each([
  ['/organizations/org/transfers', 'Stock transfers'],
  ['/organizations/org/transfers/transfer-1', 'Stock transfers'],
  ['/organizations/org/transfers/historical', 'Historical transfers'],
] as const)('marks only the most specific navigation link for %s', (pathname, label) => {
  renderAt(pathname)
  expect(currentNavigationLabels()).toEqual([expect.stringContaining(label)])
})

it('does not treat a sibling path as a transfer navigation match', () => {
  renderAt('/organizations/org/transfers-other')
  expect(currentNavigationLabels()).toEqual([])
})

it('marks the organization overview active only at the organization root', () => {
  renderAt('/organizations/org')
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Operations overview')])
  cleanup()

  renderAt('/organizations/org/stores')
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Stores')])
})

it('keeps the account context link active on the account route', () => {
  renderAt('/account')
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Your organizations')])
})

it('keeps historical navigation hidden from non-administrators', () => {
  renderAt('/organizations/org/transfers', false)
  expect(screen.queryByRole('link', { name: 'Historical transfers' })).not.toBeInTheDocument()
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Stock transfers')])
})

it('shows data imports only when the current permission enables them', () => {
  renderAt('/organizations/org/data-imports', false, false)
  expect(screen.queryByRole('link', { name: 'Data imports' })).not.toBeInTheDocument()
  cleanup()

  renderAt('/organizations/org/data-imports', false, true)
  expect(screen.getByRole('link', { name: 'Data imports' })).toHaveAttribute('href', '/organizations/org/data-imports')
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Data imports')])
})

it('shows store-scoped inventory only when the current store grants inventory access', () => {
  renderAt('/organizations/org/stores/store-1/inventory', false, false, { id: 'store-1', canReadStore: false, canReadInventory: false })
  expect(screen.queryByRole('link', { name: 'Inventory' })).not.toBeInTheDocument()
  cleanup()

  renderAt('/organizations/org/stores/store-1/inventory', false, false, { id: 'store-1', canReadStore: false, canReadInventory: true })
  expect(screen.getByRole('link', { name: 'Inventory' })).toHaveAttribute('href', '/organizations/org/stores/store-1/inventory')
  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Inventory')])
})

it('builds breadcrumbs with actual historical-transfer routes', () => {
  renderAt('/organizations/org/transfers/historical')
  const breadcrumbs = screen.getByRole('navigation', { name: 'Breadcrumb' })

  expect(within(breadcrumbs).getByRole('link', { name: 'Stock transfers' })).toHaveAttribute('href', '/organizations/org/transfers')
  expect(within(breadcrumbs).getByText('Historical transfers')).toHaveAttribute('aria-current', 'page')
})

it('marks import run details under the authorized imports navigation item', () => {
  renderAt('/organizations/org/data-imports/runs/run-1', false, true)
  const breadcrumbs = screen.getByRole('navigation', { name: 'Breadcrumb' })

  expect(currentNavigationLabels()).toEqual([expect.stringContaining('Data imports')])
  expect(within(breadcrumbs).getByRole('link', { name: 'Data imports' })).toHaveAttribute('href', '/organizations/org/data-imports')
  expect(within(breadcrumbs).getByText('Import run')).toHaveAttribute('aria-current', 'page')
})

it.each([
  ['/organizations/org/catalog/products/product-1', ['Catalog', 'Product details']],
  ['/organizations/org/catalog/lots/lot-1', ['Catalog', 'Lot details']],
  ['/organizations/org/transport-lanes/lane-1', ['Transport lanes', 'Cost history']],
] as const)('shows route-specific breadcrumbs for %s', (pathname, labels) => {
  renderAt(pathname)
  const breadcrumbs = screen.getByRole('navigation', { name: 'Breadcrumb' })
  for (const label of labels.slice(0, -1)) expect(within(breadcrumbs).getByRole('link', { name: label })).toBeInTheDocument()
  expect(within(breadcrumbs).getByText(labels.at(-1)!)).toHaveAttribute('aria-current', 'page')
})

it('provides a keyboard-operable mobile navigation disclosure that closes on Escape', async () => {
  const user = userEvent.setup()
  renderAt('/account')
  const toggle = screen.getByRole('button', { name: 'Open workspace navigation' })

  expect(toggle).toHaveAttribute('aria-expanded', 'false')
  await user.click(toggle)
  expect(toggle).toHaveAttribute('aria-expanded', 'true')
  expect(screen.getByRole('navigation', { name: 'Mobile workspace navigation' })).toBeVisible()
  await user.keyboard('{Escape}')

  expect(toggle).toHaveAttribute('aria-expanded', 'false')
  expect(toggle).toHaveFocus()
  expect(screen.queryByRole('navigation', { name: 'Mobile workspace navigation' })).not.toBeInTheDocument()
})

it('closes the mobile navigation after a browser route change', async () => {
  const user = userEvent.setup()
  renderAt('/account')
  await user.click(screen.getByRole('button', { name: 'Open workspace navigation' }))

  await act(async () => {
    routerState.route.pathname = '/organizations/org/stores'
    routerState.route.listeners.forEach(listener => { listener() })
  })

  expect(screen.getByRole('button', { name: 'Open workspace navigation' })).toHaveAttribute('aria-expanded', 'false')
  expect(screen.queryByRole('navigation', { name: 'Mobile workspace navigation' })).not.toBeInTheDocument()
})
