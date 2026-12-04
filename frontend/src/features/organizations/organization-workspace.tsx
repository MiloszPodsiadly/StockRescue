import { StateMessage } from '@/components/state-message'
import { Button } from '@/components/ui/button'
import { errorMessage } from '@/api/client'
import { OnboardingForm } from './onboarding-form'
import { OrganizationPanel } from './organization-panel'
import { OrganizationPicker } from './organization-picker'
import { useOrganizationSelection } from './use-organization-selection'

export function OrganizationWorkspace({ actorId }: { actorId: string }) {
  const selection = useOrganizationSelection(actorId)
  const { memberships, active, switching, selectionError } = selection
  if (memberships.isPending || active.isPending) return <StateMessage state="loading" title="Loading your organizations" description="Checking your current memberships." />
  if (memberships.isError || active.isError) return <div className="space-y-4"><StateMessage state="error" title="Unable to load organizations" description={errorMessage(memberships.error ?? active.error)} /><Button onClick={selection.reload}>Try again</Button></div>
  const options = memberships.data.items
  const hasSelection = Boolean(active.data && !switching && !active.isFetching && !selectionError)
  const showPicker = options.length > 0 || Boolean(active.data) || selection.offset > 0
  const showNoMemberships = selection.offset === 0 && options.length === 0 && !active.data
  const canShowOnboarding = showNoMemberships && memberships.isSuccess && active.isSuccess && !memberships.isFetching && !active.isFetching && !switching
  const organizationStep = hasSelection ? 'Selected' : options.length || selection.offset > 0 ? 'Choose an existing membership' : 'Set up or request an invitation'
  const nextStepDescription = options.length || active.data
    ? 'Choose an organization you already belong to. Selection does not grant store access.'
    : selection.offset > 0
      ? 'Return to an earlier page to review more of your current memberships.'
      : 'Set up your first organization if eligible, or ask an administrator for a private invitation link.'
  return <div className="account-organizations mt-10 space-y-7" aria-busy={switching}>
    <section className="account-next-step" aria-labelledby="account-next-step-heading">
      <div>
        <p className="editorial-eyebrow"><span aria-hidden="true" />Next step</p>
        <h2 id="account-next-step-heading">Set up your workspace.</h2>
        <p>{nextStepDescription}</p>
      </div>
      <ol className="account-progress" aria-label="Workspace setup progress">
        <li data-state="complete"><span className="account-progress-number">01</span><div><strong>Account</strong><small>Signed in</small></div></li>
        <li data-state={hasSelection ? 'complete' : 'current'} aria-current={hasSelection ? undefined : 'step'}><span className="account-progress-number">02</span><div><strong>Organization</strong><small>{organizationStep}</small></div></li>
      </ol>
    </section>
    {showPicker && <OrganizationPicker selection={selection} />}
    {selectionError && <p role="alert" className="rounded-xl border border-destructive/30 p-4 text-sm text-destructive">{selectionError}</p>}
    {switching || active.isFetching ? <StateMessage state="loading" title="Checking organization selection" description="Your previous workspace has been closed." />
      : active.data ? <OrganizationPanel key={active.data.id} actorId={actorId} organizationId={active.data.id} />
        : options.length ? <StateMessage state="empty" title="Choose an organization" description="Select a workspace above to see the access currently assigned to you." />
          : selection.offset > 0 ? <StateMessage state="empty" title="No organizations on this page" description="Return to an earlier page to review your current memberships." />
            : showNoMemberships && <section className="account-no-organizations" aria-labelledby="no-organizations-heading">
              <p className="editorial-eyebrow"><span aria-hidden="true" />No current membership</p>
              <h2 id="no-organizations-heading">No organization access yet.</h2>
              <p>If you were invited, ask an organization administrator to share the private invitation link with you. If this account is eligible, you can also set up its first organization below.</p>
            </section>}
    {canShowOnboarding && <OnboardingForm actorId={actorId} onCreated={async organization => { await selection.change(organization.id) }} onReload={selection.reload} />}
  </div>
}
