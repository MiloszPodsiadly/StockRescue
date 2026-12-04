import { render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { Pager } from './catalog-ui'

it('reports the current server page without inferring a total count', async () => {
  const user = userEvent.setup()
  const onChange = vi.fn()
  render(<Pager label="products" offset={25} hasMore onChange={onChange} count={25} />)

  expect(screen.getByRole('navigation', { name: 'products pages' })).toBeVisible()
  expect(screen.getByRole('status')).toHaveTextContent('Showing 26–50 products · more available')
  await user.click(screen.getByRole('button', { name: 'Next products' }))

  expect(onChange).toHaveBeenCalledWith(50)
})

it('describes an empty server page without suggesting a page total', () => {
  render(<Pager label="lots" offset={0} hasMore={false} onChange={vi.fn()} count={0} />)

  expect(screen.getByRole('status')).toHaveTextContent('No lots on this page')
})
