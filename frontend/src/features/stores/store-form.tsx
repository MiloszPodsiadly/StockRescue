import { AppLink } from '@/components/app-link'
import { useId, useLayoutEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useMutation } from '@tanstack/react-query'
import { Button } from '@/components/ui/button'
import { ApiError, errorMessage } from '@/api/client'
import { createStore, updateStore } from '@/api/stores'
import type { CreateStore, Store } from '@/api/stores'
import { useTenantKey, useTenantRequests } from '../organizations/tenant-requests'

const inputClass = 'mt-2 w-full min-w-0 rounded-xl border border-border bg-background px-4 py-3 text-base outline-none focus-visible:ring-2 focus-visible:ring-primary disabled:opacity-60'
const codePattern = '[A-Za-z0-9][A-Za-z0-9_\\-]{0,31}'
type Fields = Pick<CreateStore, 'code' | 'name' | 'addressLine1' | 'city' | 'postalCode' | 'countryCode' | 'zoneId'>
const empty: Fields = { code: '', name: '', addressLine1: '', city: '', postalCode: '', countryCode: '', zoneId: '' }

export function StoreForm({ organizationId, store, onSaved }: { organizationId: string, store?: Store, onSaved: (store: Store) => Promise<void> }) {
  const formId = useId()
  const scope = useTenantKey()
  const [fields, setFields] = useState<Fields>(() => store ? { code: store.code, name: store.name, addressLine1: store.addressLine1 ?? '', city: store.city ?? '', postalCode: store.postalCode ?? '', countryCode: store.countryCode ?? '', zoneId: store.zoneId } : empty)
  const [reason, setReason] = useState('')
  const [submitted, setSubmitted] = useState<CreateStore | null>(null)
  const [saved, setSaved] = useState<Store | null>(null)
  const tenantSignal = useTenantRequests()
  const request = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => { request.current?.abort() }, [])
  const action = useMutation({
    mutationKey: [...scope, 'store', store?.id ?? 'create'], gcTime: 0, retry: false,
    mutationFn: async (body: CreateStore) => {
      const controller = new AbortController()
      request.current = controller
      const signal = AbortSignal.any([tenantSignal(), controller.signal])
      const result = store
        ? await updateStore(organizationId, store.id, { name: fields.name, addressLine1: fields.addressLine1, city: fields.city, postalCode: fields.postalCode, countryCode: fields.countryCode, zoneId: fields.zoneId, version: store.version, reason }, signal)
        : await createStore(organizationId, body, signal)
      signal.throwIfAborted()
      setSaved(result)
      await onSaved(result)
    },
    onError: error => { if (error instanceof ApiError && error.status >= 400 && error.status < 500) setSubmitted(null) },
  })
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (action.isPending) return
    const body = submitted ?? { ...fields, requestId: crypto.randomUUID() }
    setSubmitted(body)
    action.mutate(body)
  }
  const frozen = action.isPending || submitted !== null
  const controlGroups = [
    { title: 'Store identity', description: 'The store code stays fixed after creation.', fields: [['code', 'Store code', 32, true], ['name', 'Store name', 160, true]] },
    { title: 'Business address', description: 'Record the address used to identify this store.', fields: [['addressLine1', 'Address line', 200, false], ['city', 'City', 100, false], ['postalCode', 'Postal code', 20, false], ['countryCode', 'Country code', 2, false]] },
    { title: 'Local business time', description: 'Store dates use this named timezone.', fields: [['zoneId', 'IANA timezone', 100, true]] },
  ] as const
  if (saved && !store) return <section aria-label="Store creation result" className="space-y-4 rounded-xl border border-primary/30 p-5"><p role="status">Store {saved.code} created.</p><AppLink href={'/organizations/' + organizationId + '/stores/' + saved.id} className="inline-flex text-primary underline">Open created store</AppLink><div><Button onClick={() => { setSaved(null); setSubmitted(null); setFields(empty); action.reset() }}>Create another store</Button></div></section>
  return <form onSubmit={submit} className="store-form-panel">
    <header className="store-form-header"><p className="editorial-eyebrow"><span aria-hidden="true" />Store record</p><h3>{store ? 'Edit store' : 'Create a store'}</h3><p>Set the store identity, recorded address and timezone used for its business dates.</p></header>
    {controlGroups.map(group => <fieldset key={group.title} className="store-form-group"><legend>{group.title}</legend><p>{group.description}</p><div className="store-form-fields">{group.fields.map(([field, label, maxLength, required]) => {
      const id = formId + '-' + field
      const helpId = id + '-help'
      return <div key={field} className={field === 'zoneId' ? 'store-form-field store-form-field--wide' : 'store-form-field'}><label htmlFor={id}>{label}</label><input id={id} name={field} required={required} maxLength={maxLength} value={fields[field] ?? ''} readOnly={field === 'code' && Boolean(store)} disabled={frozen} autoComplete={field === 'name' ? 'organization' : 'off'} pattern={field === 'code' ? codePattern : undefined} aria-describedby={field === 'code' || field === 'zoneId' ? helpId : undefined} placeholder={field === 'zoneId' ? 'Europe/Warsaw or UTC' : field === 'countryCode' ? 'PL' : undefined} onChange={event => { setFields(previous => ({ ...previous, [field]: event.target.value })) }} className={inputClass} />{field === 'code' && <p id={helpId} className="store-form-help">Unique in this organization, including archived stores. The code cannot be changed later.</p>}{field === 'zoneId' && <p id={helpId} className="store-form-help">Use a named IANA timezone such as Europe/Warsaw. UTC offsets and abbreviations are not accepted.</p>}</div>
    })}</div></fieldset>)}
    {store && <label className="store-form-reason">Reason for store change<textarea required maxLength={500} value={reason} disabled={frozen} onChange={event => { setReason(event.target.value) }} className={inputClass} /></label>}
    {action.isError && <p role="alert" className="rounded-xl border border-destructive/30 p-4 text-sm text-destructive">{errorMessage(action.error)}{submitted && ' Retry this same request to confirm an uncertain result.'}{store && action.error instanceof ApiError && action.error.status === 409 && ' Reload the saved store and review before editing again.'}</p>}
    <div className="store-form-actions"><Button type="submit" disabled={action.isPending}>{action.isPending ? 'Saving store…' : submitted ? 'Retry same store request' : store ? 'Save store changes' : 'Create store'}</Button></div>
  </form>
}
