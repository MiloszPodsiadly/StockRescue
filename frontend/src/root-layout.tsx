import { useEffect, useLayoutEffect, useRef } from 'react'
import { flushSync } from 'react-dom'
import { Outlet, useRouterState } from '@tanstack/react-router'
import { useQueryClient } from '@tanstack/react-query'
import { clearCsrf } from './api/client'
import { clearLegacyTransferIntents, subscribeSessionChanges } from './api/session-events'
import { sessionKey } from './features/auth/session'

export function RootLayout() {
  const client = useQueryClient()
  const pathname = useRouterState({ select: state => state.location.pathname })
  const previous = useRef(pathname)
  useLayoutEffect(() => {
    clearLegacyTransferIntents()
    let generation = 0
    const unsubscribe = subscribeSessionChanges(change => {
      const current = ++generation
      clearLegacyTransferIntents()
      clearCsrf()
      flushSync(() => { client.setQueryData(sessionKey, null) })
      void client.cancelQueries().then(() => {
        if (current !== generation) return
        client.removeQueries({ predicate: query => (query.queryKey[0] === 'identity' && query.queryKey[1] !== 'session') || query.queryKey[0] === 'tenant' })
        if (change === 'changed') void client.refetchQueries({ queryKey: sessionKey })
      })
    })
    return () => { generation++; unsubscribe() }
  }, [client])
  useEffect(() => {
    const title = pathname.endsWith('/storage-zones') ? 'Storage zones' : pathname.endsWith('/inventory') ? 'Inventory' : pathname.includes('/transport-lanes/') ? 'Cost history' : pathname.endsWith('/transport-lanes') ? 'Transport lanes' : pathname.endsWith('/members') ? 'Members and access' : pathname.endsWith('/settings') ? 'Settings' : pathname.includes('/stores/') ? 'Store details' : pathname.endsWith('/stores') ? 'Stores' : pathname === '/account' ? 'Your organizations' : pathname === '/sign-up' ? 'Create account' : pathname === '/sign-in' ? 'Sign in' : pathname === '/' ? 'Good food. Better decisions.' : 'Workspace'
    document.title = `${title} · StockRescue`
    const description = pathname === '/'
      ? 'Connect product and lot records, stores, inventory, manual stock transfers, data imports and team access in one food retail operations workspace.'
      : pathname === '/sign-in'
        ? 'Sign in to your StockRescue account to access its assigned organizations and stores.'
        : pathname === '/sign-up'
          ? 'Create a StockRescue account. Organization and store access are assigned separately.'
          : pathname === '/account'
            ? 'View the organizations linked to your StockRescue account and choose where to work.'
            : 'Use your assigned StockRescue organization to manage stores, products, inventory and transfers.'
    const descriptionTag = document.querySelector<HTMLMetaElement>('meta[name="description"]')
    if (descriptionTag) descriptionTag.content = description
    const previewImage = new URL('/media/landing-film-poster.webp', window.location.origin).href
    const socialMetadata: [string, string][] = [
      ['meta[property="og:title"]', document.title],
      ['meta[property="og:description"]', description],
      ['meta[property="og:image"]', previewImage],
      ['meta[name="twitter:title"]', document.title],
      ['meta[name="twitter:description"]', description],
      ['meta[name="twitter:image"]', previewImage],
    ]
    for (const [selector, content] of socialMetadata) {
      const meta = document.querySelector<HTMLMetaElement>(selector)
      if (meta) meta.content = content
    }
    if (previous.current !== pathname) {
      previous.current = pathname
      const frame = requestAnimationFrame(() => { document.querySelector<HTMLElement>('main')?.focus() })
      return () => { cancelAnimationFrame(frame) }
    }
  }, [pathname])
  return <Outlet />
}
