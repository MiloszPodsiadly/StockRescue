import { useState } from 'react'
import type { DragEvent } from 'react'

type CsvFileDropzoneProps = {
  file: File | null
  onFile: (file: File | null) => void
}

export function CsvFileDropzone({ file, onFile }: CsvFileDropzoneProps) {
  const [dragActive, setDragActive] = useState(false)

  function handleDrop(event: DragEvent<HTMLDivElement>) {
    event.preventDefault()
    setDragActive(false)
    const files = event.dataTransfer.files
    onFile(files.item?.(0) ?? files[0] ?? null)
  }

  return <div
    role="group"
    aria-label="CSV file drop area"
    onDragEnter={event => { event.preventDefault(); setDragActive(true) }}
    onDragOver={event => { event.preventDefault(); setDragActive(true) }}
    onDragLeave={event => { event.preventDefault(); setDragActive(false) }}
    onDrop={handleDrop}
    className={`rounded-2xl border-2 border-dashed p-5 transition-colors focus-within:ring-2 focus-within:ring-ring focus-within:ring-offset-2 ${dragActive ? 'border-primary bg-primary/5' : 'border-border bg-muted/20 hover:border-primary/60'}`}
  >
    <span className="block text-sm font-semibold">Choose a CSV file or drop it here</span>
    <span className="mt-1 block text-sm text-muted-foreground">One UTF-8 CSV file per import. The server checks its structure and limits.</span>
    <label htmlFor="import-csv-file" className="mt-4 block">
      <span className="sr-only">CSV file</span>
      <input
        id="import-csv-file"
        type="file"
        aria-label="CSV file"
        accept=".csv,text/csv"
        required={!file}
        onChange={event => { onFile(event.target.files?.item(0) ?? null) }}
        className="block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2 text-base file:mr-3 file:rounded-lg file:border-0 file:bg-muted file:px-3 file:py-1.5"
      />
    </label>
  </div>
}
