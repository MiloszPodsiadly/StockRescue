import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it } from 'vitest'
import { LandingPage } from './features/landing/landing-page'

describe('business landing page', () => {
  it('highlights workspace value without exposing infrastructure status', async () => {
    render(<LandingPage />)

    expect(screen.getByRole('heading', { name: /Good food\.\s*Better decisions\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: /Food is too valuable to waste\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: /Keep the context in motion\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: /A considered handoff, store to store\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: /A clear trail for the work between stores\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: /Good food deserves a clear path\./ })).toBeVisible()
    expect(screen.getByRole('heading', { name: 'Catalog and lots' })).toBeVisible()
    expect(screen.getByRole('heading', { name: 'Stores and locations' })).toBeVisible()
    expect(screen.getByRole('heading', { name: 'Manual stock transfers' })).toBeVisible()
    expect(screen.getByRole('heading', { name: 'Data imports' })).toBeVisible()
    expect(screen.getByRole('heading', { name: 'Team access' })).toBeVisible()
    expect(screen.getByText('Six connected parts of everyday stock work, from product and lot records to team access.')).toBeVisible()
    expect(screen.getByRole('link', { name: 'Explore StockRescue' })).toHaveAttribute('href', '#product-showcase')
    expect(screen.getAllByRole('link', { name: 'Create an account' }).map(link => link.getAttribute('href'))).toEqual(['/sign-up', '/sign-up'])
    expect(screen.getAllByRole('link', { name: 'Sign in' }).map(link => link.getAttribute('href'))).toEqual(['/sign-in', '/sign-in', '/sign-in', '/sign-in'])
    expect(screen.getByRole('navigation', { name: 'Public navigation' })).toBeVisible()
    expect(screen.getByRole('navigation', { name: 'Landing page chapters' })).toBeVisible()
    expect(screen.getByRole('navigation', { name: 'Landing page chapters' }).querySelectorAll('a')).toHaveLength(5)
    expect(screen.queryByText(/backend|connection|service availability/i)).not.toBeInTheDocument()
    expect(screen.getByRole('status')).toHaveTextContent('Discover')

    const user = userEvent.setup()
    await user.tab()
    expect(screen.getByRole('link', { name: 'Skip to content' })).toHaveFocus()
  })
})
