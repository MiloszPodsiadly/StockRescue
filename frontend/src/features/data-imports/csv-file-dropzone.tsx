import { useEffect, useRef, useState } from 'react'
import type { ChangeEvent, DragEvent } from 'react'

type CsvFileDropzoneProps = {
  file: File | null
  onFile: (file: File | null) => void
  disabled?: boolean
}

type Feedback = { kind: 'error' | 'hint', message: string }

export function CsvFileDropzone({ file, onFile, disabled = false }: CsvFileDropzoneProps) {
  const inputRef = useRef<HTMLInputElement>(null)
  const [dragActive, setDragActive] = useState(false)
  const [feedback, setFeedback] = useState<Feedback | null>(null)

  useEffect(() => {
    if (!file && inputRef.current) inputRef.current.value = ''
  }, [file])

  function handleFiles(files: File[], source: 'picker' | 'drop') {
    if (files.length === 0) {
      setFeedback({
        kind: source === 'drop' ? 'error' : 'hint',
        message: source === 'drop'
          ? 'No file was dropped. Choose one CSV file to continue.'
          : 'File selection was canceled. The current file is unchanged.',
      })
      return
    }
    if (files.length > 1) {
      setFeedback({ kind: 'error', message: 'Choose one CSV file at a time. The current selection was kept.' })
      return
    }

    const selected = files[0]
    if (!selected) return
    onFile(selected)
    setFeedback(/\.csv$/i.test(selected.name)
      ? null
      : { kind: 'hint', message: 'The file name does not end in .csv. The server will check its contents.' })
  }

  function handleInputChange(event: ChangeEvent<HTMLInputElement>) {
    const input = event.currentTarget
    const files = Array.from(input.files ?? [])
    // Keep File bytes in React state; the native control remains empty so the
    // same file can be selected again and a dropped file cannot disagree with it.
    input.value = ''
    if (disabled) return
    handleFiles(files, 'picker')
  }

  function handleDrop(event: DragEvent<HTMLDivElement>) {
    event.preventDefault()
    setDragActive(false)
    if (disabled) return
    const files = Array.from(event.dataTransfer.files)
    if (inputRef.current) inputRef.current.value = ''
    handleFiles(files, 'drop')
  }

  function clearSelection() {
    if (disabled) return
    if (inputRef.current) inputRef.current.value = ''
    setFeedback(null)
    onFile(null)
  }

  return <div
    role="group"
    aria-label="CSV drop area"
    aria-disabled={disabled || undefined}
    onDragEnter={event => { event.preventDefault(); if (!disabled) setDragActive(true) }}
    onDragOver={event => { event.preventDefault(); if (!disabled) setDragActive(true) }}
    onDragLeave={event => { event.preventDefault(); setDragActive(false) }}
    onDrop={handleDrop}
    className={`rounded-2xl border-2 border-dashed p-5 transition-colors focus-within:ring-2 focus-within:ring-ring focus-within:ring-offset-2 ${disabled ? 'border-border bg-muted/20 opacity-70' : dragActive ? 'border-primary bg-primary/5' : 'border-border bg-muted/20 hover:border-primary/60'}`}
  >
    <span className="block text-sm font-semibold">Choose a CSV file or drop it here</span>
    <span className="mt-1 block text-sm text-muted-foreground">One UTF-8 CSV file per import. The server checks its structure and limits.</span>
    <label htmlFor="import-csv-file" className="mt-4 block">
      <span className="sr-only">CSV file to upload</span>
      <input
        ref={inputRef}
        id="import-csv-file"
        type="file"
        aria-label="CSV file to upload"
        accept=".csv,text/csv"
        required={!file}
        disabled={disabled}
        onChange={handleInputChange}
        className="block min-h-11 w-full rounded-xl border border-border bg-background px-3 py-2 text-base file:mr-3 file:rounded-lg file:border-0 file:bg-muted file:px-3 file:py-1.5 disabled:cursor-not-allowed"
      />
    </label>
    {file && <button
      type="button"
      disabled={disabled}
      onClick={clearSelection}
      className="mt-3 min-h-11 rounded-xl border border-border bg-background px-4 py-2 text-sm font-semibold text-primary underline-offset-4 hover:underline focus-visible:outline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring disabled:cursor-not-allowed"
    >Remove selected CSV file</button>}
    {feedback && <p role={feedback.kind === 'error' ? 'alert' : 'status'} className="mt-3 text-sm text-muted-foreground">{feedback.message}</p>}
  </div>
}
