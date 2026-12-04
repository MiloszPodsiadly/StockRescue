import { useLayoutEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useMutation } from '@tanstack/react-query'
import { Button } from '@/components/ui/button'
import { ApiError, errorMessage } from '@/api/client'
import { onboardOrganization } from '@/api/organizations'
import type { OnboardingRequest, Organization } from '@/api/organizations'

export function OnboardingForm({ actorId, onCreated, onReload }: { actorId: string, onCreated: (organization: Organization) => Promise<void>, onReload: () => void }) {
  const [name, setName] = useState('')
  const [submitted, setSubmitted] = useState<OnboardingRequest | null>(null)
  const request = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => { request.current?.abort() }, [])
  const creation = useMutation({
    mutationKey: ['identity', actorId, 'onboarding'], retry: false,
    gcTime: 0,
    mutationFn: async (body: OnboardingRequest) => {
      request.current?.abort()
      const controller = new AbortController()
      request.current = controller
      const organization = await onboardOrganization(body, controller.signal)
      controller.signal.throwIfAborted()
      await onCreated(organization)
    },
    onError: error => {
      if (error instanceof ApiError && error.status === 400 && error.code === 'INVALID_REQUEST') setSubmitted(null)
    },
  })
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (creation.isPending) return
    const body = submitted ?? { requestId: crypto.randomUUID(), name: name.trim() }
    setSubmitted(body)
    creation.mutate(body)
  }
  const conflict = creation.error instanceof ApiError && creation.error.code === 'ONBOARDING_CONFLICT'
  const unavailable = creation.error instanceof ApiError && creation.error.code === 'RESOURCE_NOT_FOUND'
  return (
    <section aria-labelledby="onboarding-heading" className="account-onboarding-card">
      <p className="editorial-eyebrow"><span aria-hidden="true" />First-organization setup</p>
      <h2 id="onboarding-heading">Create your first organization.</h2>
      <p className="account-onboarding-intro">Set up a workspace for your team. The server checks whether this account can complete first-organization setup, and creates the organization with you as its initial Org Admin.</p>
      {conflict || unavailable ? <div className="account-onboarding-unavailable" role="status">
        <p><strong>First-organization setup is unavailable.</strong> The server did not authorize this request for the account. Refresh current memberships; if you should have access, ask an organization administrator for a private invitation link.</p>
        <Button type="button" variant="outline" onClick={onReload}>Refresh organizations</Button>
      </div> : <>
        <form onSubmit={submit} className="account-onboarding-form">
          <div className="organization-picker-field"><label htmlFor="organization-name" className="text-sm font-medium">Organization name</label><input id="organization-name" name="organization-name" required maxLength={160} autoComplete="organization" value={name} onChange={event => { setName(event.target.value) }} disabled={submitted !== null} className="mt-2 w-full rounded-xl border border-border bg-background px-4 py-3 text-base outline-none focus-visible:ring-2 focus-visible:ring-primary disabled:opacity-60" aria-describedby="organization-help" /><p id="organization-help" className="organization-picker-help">This setup can be completed once per account. Organization names may be shared by different teams.</p></div>
          {creation.isError && <p role="alert" className="rounded-xl border border-destructive/30 p-4 text-sm text-destructive">{errorMessage(creation.error)}{submitted && ' Retry the same request to confirm the result safely.'}</p>}
          <Button type="submit" disabled={creation.isPending || !name.trim()}>{creation.isPending ? 'Creating organization…' : submitted ? 'Retry organization setup' : 'Create organization'}</Button>
        </form>
        <p className="account-onboarding-next"><strong>After setup:</strong> configure the organization’s stores, then invite teammates with only the access they need. No stores or other members are added automatically.</p>
      </>}
    </section>
  )
}
