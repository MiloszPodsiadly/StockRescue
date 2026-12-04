import { useEffect, useRef, useState } from 'react'
import type { ReactNode } from 'react'
import { Building2, ChevronRight, FileUp, History, Menu, Package, Settings, Store, Truck, Users, X } from 'lucide-react'
import type { LucideIcon } from 'lucide-react'
import { useRouter, useRouterState } from '@tanstack/react-router'
import { Button } from './ui/button'
import { AppLink } from './app-link'
import { BrandMark } from './brand-mark'
import { projectWorkspaceAvailability } from '@/features/organizations/workspace-availability'
import type { WorkspaceAvailability } from '@/features/organizations/workspace-availability'

type WorkspaceLink = { href: string, text: string, icon: LucideIcon }
type WorkspaceGroup = { title: string, links: WorkspaceLink[] }
export type StoreNavigationContext = { id: string }
type Breadcrumb = { label: string, href?: string }

export function WorkspaceFrame({ children, organizationId, organizationName, currentStore, availability, sidebar, onSignOut, signingOut = false }: { children: ReactNode, organizationId?: string, organizationName?: string, currentStore?: StoreNavigationContext, availability?: WorkspaceAvailability, sidebar?: ReactNode, onSignOut?: () => void, signingOut?: boolean }) {
  const router = useRouter()
  const pathname = useRouterState({ select: state => state.location.pathname })
  const [mobileNavigationOpen, setMobileNavigationOpen] = useState(false)
  const mobileNavigationButton = useRef<HTMLButtonElement>(null)
  const base = organizationId ? `/organizations/${organizationId}` : ''
  const permissions = availability ?? projectWorkspaceAvailability(undefined, undefined)
  const groups = navigationGroups({ base, organizationId, availability: permissions })
  const links = groups.flatMap(group => group.links)
  const selectedHref = links.filter(({ href }) => pathname === href || (href !== base && pathname.startsWith(`${href}/`)))
    .reduce((mostSpecific, { href }) => href.length > mostSpecific.length ? href : mostSpecific, '')
  const breadcrumbs = workspaceBreadcrumbs(pathname, organizationId, organizationName, currentStore)

  useEffect(() => router.history.subscribe(() => { setMobileNavigationOpen(false) }), [router])
  useEffect(() => {
    if (!mobileNavigationOpen) return
    function closeOnEscape(event: KeyboardEvent) {
      if (event.key !== 'Escape') return
      setMobileNavigationOpen(false)
      mobileNavigationButton.current?.focus()
    }
    document.addEventListener('keydown', closeOnEscape)
    return () => { document.removeEventListener('keydown', closeOnEscape) }
  }, [mobileNavigationOpen])

  return <div className="workspace-shell min-h-svh bg-background text-foreground">
    <a href="#workspace-content" className="skip-link">Skip to content</a>
    <header className="workspace-header">
      <div className="workspace-topbar-inner">
        <AppLink href="/account" aria-label="StockRescue workspace" className="brand-link workspace-topbar-brand"><BrandMark /></AppLink>
        {(organizationName || sidebar) && <div className="workspace-topbar-context">
          {organizationName && <div className="workspace-current-organization"><span>Current organization</span><strong>{organizationName}</strong></div>}
          {sidebar && <div className="workspace-context-selector">{sidebar}</div>}
        </div>}
        <div className="workspace-topbar-actions">
          <Button ref={mobileNavigationButton} type="button" variant="outline" className="workspace-mobile-navigation-toggle" aria-label={mobileNavigationOpen ? 'Close workspace navigation' : 'Open workspace navigation'} aria-expanded={mobileNavigationOpen} aria-controls="workspace-mobile-navigation" onClick={() => { setMobileNavigationOpen(open => !open) }}>
            {mobileNavigationOpen ? <X aria-hidden="true" /> : <Menu aria-hidden="true" />}<span>{mobileNavigationOpen ? 'Close' : 'Menu'}</span>
          </Button>
          {onSignOut && <Button variant="outline" onClick={onSignOut} busy={signingOut}>{signingOut ? 'Signing out…' : 'Sign out'}</Button>}
        </div>
      </div>
      <div id="workspace-mobile-navigation" className="workspace-mobile-navigation" hidden={!mobileNavigationOpen}>
        <WorkspaceNavigation groups={groups} selectedHref={selectedHref} label="Mobile workspace navigation" idPrefix="mobile" onNavigate={() => { setMobileNavigationOpen(false) }} />
        <AppLink href="/" className="workspace-home-link">Public site</AppLink>
      </div>
    </header>
    <div className="workspace-body">
      <aside className="workspace-sidebar" aria-label="Workspace sidebar">
        <WorkspaceNavigation groups={groups} selectedHref={selectedHref} label="Workspace navigation" idPrefix="desktop" />
        <AppLink href="/" className="workspace-home-link">Public site</AppLink>
      </aside>
      <div className="workspace-content-column">
        {breadcrumbs.length > 0 && <WorkspaceBreadcrumbs items={breadcrumbs} />}
        <main id="workspace-content" tabIndex={-1} className="workspace-main">{children}</main>
      </div>
    </div>
  </div>
}

function navigationGroups({ base, organizationId, availability }: { base: string, organizationId?: string, availability: WorkspaceAvailability }): WorkspaceGroup[] {
  if (!organizationId) return [{ title: 'Overview', links: [{ href: '/account', text: 'Account and organizations', icon: Building2 }] }]
  const groups: WorkspaceGroup[] = [
    { title: 'Overview', links: [
      ...(availability.operationsOverview ? [{ href: base, text: 'Operations overview', icon: Building2 }] : []),
      { href: '/account', text: 'Your organizations', icon: Building2 },
    ] },
    { title: 'Operations', links: [
      ...(availability.catalog ? [{ href: `${base}/catalog`, text: 'Catalog', icon: Package }] : []),
      ...(availability.stores ? [{ href: `${base}/stores`, text: 'Stores', icon: Store }] : []),
      ...(availability.transfers ? [{ href: `${base}/transfers`, text: 'Stock transfers', icon: Truck }] : []),
    ] },
  ]
  if (availability.currentStore) {
    const storeLinks: WorkspaceLink[] = []
    if (availability.currentStore.canReadStore) storeLinks.push({ href: `${base}/stores/${availability.currentStore.id}`, text: 'Current store', icon: Store })
    if (availability.currentStore.canReadInventory) storeLinks.push({ href: `${base}/stores/${availability.currentStore.id}/inventory`, text: 'Inventory', icon: Package })
    if (storeLinks.length) groups.push({ title: 'Current store', links: storeLinks })
  }
  if (availability.dataImports) groups.push({ title: 'Data', links: [{ href: `${base}/data-imports`, text: 'Data imports', icon: FileUp }] })
  const administration: WorkspaceLink[] = []
  if (availability.historicalTransfers) administration.push({ href: `${base}/transfers/historical`, text: 'Historical transfers', icon: History })
  if (availability.transportLanes) administration.push({ href: `${base}/transport-lanes`, text: 'Transport lanes', icon: Truck })
  if (availability.members) administration.push({ href: `${base}/members`, text: 'Members and access', icon: Users })
  if (administration.length) groups.push({ title: 'Administration', links: administration })
  if (availability.settings) groups.push({ title: 'Settings', links: [{ href: `${base}/settings`, text: 'Settings', icon: Settings }] })
  return groups
}

function WorkspaceNavigation({ groups, selectedHref, label, idPrefix, onNavigate }: { groups: WorkspaceGroup[], selectedHref: string, label: string, idPrefix: string, onNavigate?: () => void }) {
  return <nav aria-label={label} className="workspace-navigation">
    {groups.filter(group => group.links.length > 0).map(group => <section key={group.title} className="workspace-navigation-group" aria-labelledby={`${idPrefix}-navigation-${slug(group.title)}`}>
      <h2 id={`${idPrefix}-navigation-${slug(group.title)}`} className="workspace-navigation-heading">{group.title}</h2>
      <ul>{group.links.map(({ href, text, icon: Icon }) => {
        const selected = href === selectedHref
        return <li key={href}><AppLink href={href} onClick={onNavigate} aria-current={selected ? 'page' : undefined} className={`workspace-navigation-link ${selected ? 'is-selected' : ''}`}><Icon aria-hidden="true" className="size-4 shrink-0" /><span>{text}</span></AppLink></li>
      })}</ul>
    </section>)}
  </nav>
}

function WorkspaceBreadcrumbs({ items }: { items: Breadcrumb[] }) {
  return <nav aria-label="Breadcrumb" className="workspace-breadcrumbs">
    <ol>{items.map((item, index) => <li key={`${item.label}-${index}`}>
      {index > 0 && <ChevronRight aria-hidden="true" className="workspace-breadcrumb-separator" />}
      {index === items.length - 1 ? <span aria-current="page">{item.label}</span> : item.href ? <AppLink href={item.href}>{item.label}</AppLink> : <span>{item.label}</span>}
    </li>)}</ol>
  </nav>
}

function workspaceBreadcrumbs(pathname: string, organizationId?: string, organizationName?: string, currentStore?: StoreNavigationContext): Breadcrumb[] {
  if (pathname === '/account') return [{ label: 'Account and organizations' }]
  if (!organizationId) return []
  const base = `/organizations/${organizationId}`
  const parts = pathname.slice(base.length).split('/').filter(Boolean)
  if (!parts.length) return [{ label: 'Your organizations', href: '/account' }, { label: organizationName ?? 'Organization' }, { label: 'Operations overview' }]
  const storeLabel = currentStore?.id === parts[1] ? 'Current store' : 'Store'
  let page: Breadcrumb[]
  if (parts[0] === 'catalog') page = parts[1] === 'products'
    ? [{ label: 'Catalog', href: `${base}/catalog` }, { label: 'Product details' }]
    : parts[1] === 'lots' ? [{ label: 'Catalog', href: `${base}/catalog` }, { label: 'Lot details' }] : [{ label: 'Catalog' }]
  else if (parts[0] === 'stores') {
    const stores: Breadcrumb = { label: 'Stores', href: `${base}/stores` }
    page = parts.length === 1 ? [{ label: 'Stores' }] : [stores, { label: storeLabel, href: `${base}/stores/${parts[1]}` }]
    if (parts[2] === 'inventory') page.push({ label: 'Inventory' })
    else if (parts[2] === 'storage-zones') page.push({ label: 'Storage zones' })
    else if (parts[2] === 'storage-locations') page.push({ label: 'Storage locations' })
  } else if (parts[0] === 'data-imports') page = parts[1] === 'runs' ? [{ label: 'Data imports', href: `${base}/data-imports` }, { label: 'Import run' }] : [{ label: 'Data imports' }]
  else if (parts[0] === 'transfers') page = parts[1] === 'historical'
    ? [{ label: 'Stock transfers', href: `${base}/transfers` }, { label: 'Historical transfers' }]
    : parts.length > 1 ? [{ label: 'Stock transfers', href: `${base}/transfers` }, { label: 'Transfer details' }] : [{ label: 'Stock transfers' }]
  else if (parts[0] === 'transport-lanes') page = parts.length > 1 ? [{ label: 'Transport lanes', href: `${base}/transport-lanes` }, { label: 'Cost history' }] : [{ label: 'Transport lanes' }]
  else if (parts[0] === 'members') page = [{ label: 'Members and access' }]
  else if (parts[0] === 'settings') page = [{ label: 'Settings' }]
  else page = []
  return [{ label: 'Your organizations', href: '/account' }, { label: organizationName ?? 'Organization' }, ...page]
}

function slug(value: string) { return value.toLowerCase().replaceAll(' ', '-') }
