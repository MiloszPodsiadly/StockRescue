import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { CsvFileDropzone } from './csv-file-dropzone'

it('uses a real accessible file input and requires it only until a file is selected', async () => {
  const user = userEvent.setup()
  const onFile = vi.fn()
  const file = new File(['sku,quantity\nA-1,4'], 'stock.csv', { type: 'text/csv' })
  const { rerender } = render(<CsvFileDropzone file={null} onFile={onFile} />)

  const input = screen.getByLabelText('CSV file') as HTMLInputElement
  expect(input.type).toBe('file')
  expect(input.accept).toBe('.csv,text/csv')
  await user.upload(input, file)
  expect(onFile).toHaveBeenCalledWith(file)

  rerender(<CsvFileDropzone file={file} onFile={onFile} />)
  expect(input.required).toBe(false)
})

it('accepts a dropped file through the same file-selection callback', () => {
  const onFile = vi.fn()
  const file = new File(['sku,quantity\nA-1,4'], 'stock.csv', { type: 'text/csv' })
  render(<CsvFileDropzone file={null} onFile={onFile} />)

  fireEvent.drop(screen.getByRole('group', { name: 'CSV file drop area' }), {
    dataTransfer: { files: [file] },
  })

  expect(onFile).toHaveBeenCalledWith(file)
})
