import { fireEvent, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { expect, it, vi } from 'vitest'
import { CsvFileDropzone } from './csv-file-dropzone'

it('keeps one accessible picker selection in memory and allows the same file to be selected again', async () => {
  const user = userEvent.setup()
  const onFile = vi.fn()
  const file = new File(['sku,quantity\nA-1,4'], 'stock.csv', { type: 'text/csv' })
  const { rerender } = render(<CsvFileDropzone file={null} onFile={onFile} />)

  const input = screen.getByLabelText('CSV file to upload', { exact: true }) as HTMLInputElement
  expect(input.type).toBe('file')
  expect(input.accept).toBe('.csv,text/csv')
  expect(input.required).toBe(true)
  await user.upload(input, file)
  expect(onFile).toHaveBeenNthCalledWith(1, file)
  expect(input.value).toBe('')

  rerender(<CsvFileDropzone file={file} onFile={onFile} />)
  expect(input.required).toBe(false)
  expect(screen.getByRole('button', { name: 'Remove selected CSV file' })).toBeEnabled()
  await user.upload(input, file)
  expect(onFile).toHaveBeenNthCalledWith(2, file)
})

it('keeps picker and drop selections synchronized in either direction', async () => {
  const user = userEvent.setup()
  const onFile = vi.fn()
  const pickerFile = new File(['picker'], 'picker.csv', { type: 'text/csv' })
  const droppedFile = new File(['drop'], 'drop.csv', { type: 'text/csv' })
  const { rerender } = render(<CsvFileDropzone file={null} onFile={onFile} />)
  const input = screen.getByLabelText('CSV file to upload', { exact: true }) as HTMLInputElement
  const dropArea = screen.getByRole('group', { name: 'CSV drop area' })

  await user.upload(input, pickerFile)
  rerender(<CsvFileDropzone file={pickerFile} onFile={onFile} />)
  fireEvent.drop(dropArea, { dataTransfer: { files: fileList(droppedFile) } })
  expect(onFile).toHaveBeenLastCalledWith(droppedFile)
  expect(input.value).toBe('')

  rerender(<CsvFileDropzone file={null} onFile={onFile} />)
  fireEvent.drop(dropArea, { dataTransfer: { files: fileList(droppedFile) } })
  rerender(<CsvFileDropzone file={droppedFile} onFile={onFile} />)
  await user.upload(input, pickerFile)
  expect(onFile).toHaveBeenLastCalledWith(pickerFile)
  expect(input.value).toBe('')
})

it('keeps the existing file when a drop is empty or contains multiple files', () => {
  const onFile = vi.fn()
  const existing = new File(['existing'], 'existing.csv', { type: 'text/csv' })
  const first = new File(['first'], 'first.csv', { type: 'text/csv' })
  const second = new File(['second'], 'second.csv', { type: 'text/csv' })
  render(<CsvFileDropzone file={existing} onFile={onFile} />)
  const dropArea = screen.getByRole('group', { name: 'CSV drop area' })

  fireEvent.drop(dropArea, { dataTransfer: { files: fileList() } })
  expect(screen.getByRole('alert')).toHaveTextContent('No file was dropped')
  expect(onFile).not.toHaveBeenCalled()
  expect(screen.getByRole('button', { name: 'Remove selected CSV file' })).toBeInTheDocument()

  fireEvent.drop(dropArea, { dataTransfer: { files: fileList(first, second) } })
  expect(screen.getByRole('alert')).toHaveTextContent('Choose one CSV file at a time')
  expect(screen.getByRole('alert')).toHaveTextContent('current selection was kept')
  expect(onFile).not.toHaveBeenCalled()
})

it('preserves the selection when the picker is canceled and clears it on a parent reset', async () => {
  const user = userEvent.setup()
  const onFile = vi.fn()
  const file = new File(['sku'], 'stock.csv', { type: 'text/csv' })
  const { rerender } = render(<CsvFileDropzone file={null} onFile={onFile} />)
  const input = screen.getByLabelText('CSV file to upload', { exact: true }) as HTMLInputElement

  await user.upload(input, file)
  rerender(<CsvFileDropzone file={file} onFile={onFile} />)
  fireEvent.change(input, { target: { files: fileList() } })
  expect(screen.getByRole('status')).toHaveTextContent('File selection was canceled')
  expect(screen.getByRole('button', { name: 'Remove selected CSV file' })).toBeInTheDocument()
  expect(onFile).toHaveBeenCalledTimes(1)

  rerender(<CsvFileDropzone file={null} onFile={onFile} />)
  expect(input.value).toBe('')
  expect(input.required).toBe(true)
  expect(screen.queryByRole('button', { name: 'Remove selected CSV file' })).not.toBeInTheDocument()
})

it('treats file type as a hint and rejects attempts to change selection during upload', async () => {
  const user = userEvent.setup()
  const onFile = vi.fn()
  const csvWithoutMime = new File(['sku'], 'stock.csv', { type: 'application/octet-stream' })
  const nonCsvName = new File(['sku'], 'stock.data', { type: '' })
  const { rerender } = render(<CsvFileDropzone file={null} onFile={onFile} />)
  const input = screen.getByLabelText('CSV file to upload', { exact: true }) as HTMLInputElement

  await user.upload(input, csvWithoutMime)
  expect(onFile).toHaveBeenLastCalledWith(csvWithoutMime)
  expect(screen.queryByRole('alert')).not.toBeInTheDocument()

  rerender(<CsvFileDropzone file={csvWithoutMime} onFile={onFile} />)
  fireEvent.drop(screen.getByRole('group', { name: 'CSV drop area' }), {
    dataTransfer: { files: fileList(nonCsvName) },
  })
  expect(onFile).toHaveBeenLastCalledWith(nonCsvName)
  expect(screen.getByRole('status')).toHaveTextContent('server will check its contents')

  rerender(<CsvFileDropzone file={nonCsvName} onFile={onFile} disabled />)
  expect(input).toBeDisabled()
  expect(screen.getByRole('group', { name: 'CSV drop area' })).toHaveAttribute('aria-disabled', 'true')
  expect(screen.getByRole('button', { name: 'Remove selected CSV file' })).toBeDisabled()
  fireEvent.drop(screen.getByRole('group', { name: 'CSV drop area' }), {
    dataTransfer: { files: fileList(csvWithoutMime) },
  })
  expect(onFile).toHaveBeenCalledTimes(2)
})

function fileList(...files: File[]) {
  return Object.assign(files, { item: (index: number) => files[index] ?? null }) as unknown as FileList
}
