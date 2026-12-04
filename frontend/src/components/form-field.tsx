import { cloneElement, isValidElement, useId } from 'react'
import type { ReactElement, ReactNode } from 'react'

export const inputClass = 'mt-2 w-full min-w-0 rounded-xl border border-border bg-background px-4 py-3 text-base focus-visible:outline-2 focus-visible:outline-primary aria-invalid:border-destructive aria-invalid:ring-2 aria-invalid:ring-destructive/20 disabled:opacity-60'
type FormControlProps = {
  id?: string
  'aria-describedby'?: string
  'aria-invalid'?: boolean | 'true' | 'false'
}

function mergeDescriptions(...values: (string | undefined)[]) {
  const ids = [...new Set(values.flatMap(value => value?.split(/\s+/).filter(Boolean) ?? []))]
  return ids.length ? ids.join(' ') : undefined
}

export function Field({ label, children, help, error }: { label: string, children: (id: string, description: string | undefined) => ReactNode, help?: string, error?: string }) {
  const id = useId()
  const helpId = help ? `${id}-help` : undefined
  const errorId = error ? `${id}-error` : undefined
  const describedBy = mergeDescriptions(helpId, errorId)
  const control = children(id, describedBy)
  const controlElement = isValidElement(control) ? control as ReactElement<FormControlProps> : undefined
  const accessibleControl = controlElement
    ? cloneElement(controlElement, {
      id,
      'aria-describedby': mergeDescriptions(controlElement.props['aria-describedby'], describedBy),
      'aria-invalid': error ? true : controlElement.props['aria-invalid'],
    })
    : control

  return <div className="min-w-0"><label htmlFor={id} className="block text-sm font-medium">{label}</label>{accessibleControl}{help && <p id={helpId} className="mt-2 text-sm text-muted-foreground">{help}</p>}{error && <p id={errorId} role="alert" className="mt-2 text-sm text-destructive">{error}</p>}</div>
}
