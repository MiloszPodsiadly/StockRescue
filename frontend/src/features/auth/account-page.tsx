import { useState } from 'react'
import { Button } from '@/components/ui/button'
import { WorkspaceFrame } from '@/components/workspace-frame'
import { OrganizationWorkspace } from '../organizations/organization-workspace'
import { Workspace } from './workspace'

export function AccountPage() {
  return <Workspace>{(account, onSignOut) => <AccountOverview account={account} onSignOut={onSignOut} />}</Workspace>
}

function AccountOverview({ account, onSignOut }: { account: { id: string, email: string, createdAt: string }, onSignOut: () => void }) {
  const [copyStatus, setCopyStatus] = useState('')
  const canCopyReference = typeof navigator !== 'undefined' && typeof navigator.clipboard?.writeText === 'function'
  async function copyReference() {
    try {
      await navigator.clipboard.writeText(account.id)
      setCopyStatus('Account reference copied.')
    } catch {
      setCopyStatus('Copy failed. Select and copy the reference manually.')
    }
  }

  return <WorkspaceFrame onSignOut={onSignOut}>
    <section className="account-overview" aria-labelledby="account-heading">
      <div className="account-introduction">
        <p className="editorial-eyebrow"><span aria-hidden="true" />Your account</p>
        <h1 id="account-heading" className="account-title">Choose where to work.</h1>
        <p className="account-description">Select an organization you currently belong to, or set up your first if this account is eligible. Organization membership and store access are checked separately.</p>
      </div>
      <div className="account-identity-panel">
        <dl className="account-facts">
          <div><dt>Email address</dt><dd>{account.email}</dd></div>
          <div><dt>Member since</dt><dd>{new Intl.DateTimeFormat(undefined, { dateStyle: 'long' }).format(new Date(account.createdAt))}</dd></div>
        </dl>
        <div className="account-reference">
          <div className="account-reference-copy">
            <dl><div><dt>Your account reference</dt><dd data-account-reference>{account.id}</dd></div></dl>
            <p>Use this reference when an organization administrator verifies your identity through a trusted channel.</p>
            {copyStatus && <p role="status" aria-live="polite">{copyStatus}</p>}
          </div>
          {canCopyReference && <Button type="button" variant="outline" onClick={() => { void copyReference() }}>Copy reference</Button>}
        </div>
      </div>
      <OrganizationWorkspace key={account.id} actorId={account.id} />
    </section>
  </WorkspaceFrame>
}
