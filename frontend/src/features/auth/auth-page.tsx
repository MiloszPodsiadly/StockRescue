import { useLayoutEffect, useRef, useState } from 'react'
import type { FormEvent } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Link, useNavigate } from '@tanstack/react-router'
import { ArrowLeft, Eye, EyeOff, LoaderCircle } from 'lucide-react'
import { Button } from '@/components/ui/button'
import { BrandMark } from '@/components/brand-mark'
import { Field, inputClass } from '@/components/form-field'
import { errorMessage, signIn, signUp } from '@/api/auth'
import { sessionKey } from './session'

function AuthPage({ mode }: { mode: 'sign-in' | 'sign-up' }) {
  const registering = mode === 'sign-up'
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [passwordVisible, setPasswordVisible] = useState(false)
  const [validation, setValidation] = useState('')
  const [registered, setRegistered] = useState(false)
  const passwordInput = useRef<HTMLInputElement>(null)
  const request = useRef<AbortController | null>(null)
  useLayoutEffect(() => () => { request.current?.abort() }, [])
  const queryClient = useQueryClient()
  const navigate = useNavigate()
  const action = useMutation({
    mutationKey: ['identity', mode], retry: false, gcTime: 0,
    mutationFn: async () => {
      const controller = new AbortController(); request.current = controller
      if (registering) {
        await signUp({ email: email.trim(), password }, controller.signal)
        controller.signal.throwIfAborted()
        return null
      }
      const account = await signIn({ email: email.trim(), password }, controller.signal)
      controller.signal.throwIfAborted()
      return account
    },
    onSuccess: async account => {
      if (account) {
        await queryClient.cancelQueries()
        queryClient.clear()
        queryClient.setQueryData(sessionKey, account)
        await navigate({ to: '/account', replace: true })
      } else {
        setRegistered(true)
      }
    },
    onSettled: () => { setPassword(''); setPasswordVisible(false) },
  })

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault()
    if (action.isPending) return
    if (password.length < 12 || new TextEncoder().encode(password).length > 72) {
      setValidation('Use at least 12 characters and at most 72 bytes. Spaces are preserved.')
      passwordInput.current?.focus()
      return
    }
    setValidation('')
    action.mutate()
  }

  return (
    <div className="auth-page">
      <a href="#auth-content" className="skip-link">Skip to content</a>
      <header className="editorial-container auth-header">
        <Link to="/" aria-label="StockRescue home" className="brand-link"><BrandMark /></Link>
        <Link to="/" className="auth-home-link"><ArrowLeft aria-hidden="true" className="size-4" />Back to home</Link>
      </header>
      <main id="auth-content" tabIndex={-1} className="editorial-container auth-main">
        <section className="auth-story" aria-labelledby="auth-heading">
          <p className="editorial-eyebrow"><span aria-hidden="true" />Your StockRescue workspace</p>
          <h1 id="auth-heading" className="auth-title">{registering ? 'A place for your team to grow.' : 'Good to see you again.'}</h1>
          <p className="auth-description">{registering ? 'Start with your own account. Organization and store access are assigned separately.' : 'Sign in to your account. Access to each organization and store is checked when you use it.'}</p>
          <p className="auth-note">One account. Access shaped by your current organization and store assignments.</p>
          <figure className="auth-story-visual">
            <img src="/media/landing-journey-still.webp" alt="Peaches moving along a sorting conveyor." width="960" height="1024" decoding="async" />
            <figcaption>Careful work, recorded from source to store.</figcaption>
          </figure>
        </section>
        <section className="auth-form-panel" aria-labelledby="form-heading">
          <h2 id="form-heading" className="text-2xl font-semibold">{registering ? 'Create your account' : 'Sign in'}</h2>
          {registered ? (
            <div role="status" className="mt-6 space-y-5">
              <p className="leading-relaxed text-muted-foreground">Your registration request was processed. Sign in with your details. If you already had an account, use your existing password.</p>
              <Link to="/sign-in" className="inline-flex rounded-xl bg-primary px-5 py-3 font-medium text-primary-foreground">Continue to sign in</Link>
            </div>
          ) : (
            <form className="mt-7 space-y-5" onSubmit={submit}>
              <Field label="Email address">{id => <input id={id} name="email" type="email" autoComplete="email" required maxLength={254} value={email} onChange={event => { setEmail(event.target.value) }} disabled={action.isPending} className={inputClass} />}</Field>
              <div className="auth-password-control">
                <Field label="Password" help="12–72 bytes. Spaces are preserved. A longer passphrase is easier to remember." error={validation || undefined}>{(id, description) => <input ref={passwordInput} id={id} name="password" type={passwordVisible ? 'text' : 'password'} autoComplete={registering ? 'new-password' : 'current-password'} required minLength={12} maxLength={72} value={password} onChange={event => {
                  const value = event.target.value
                  setPassword(value)
                  if (value.length >= 12 && new TextEncoder().encode(value).length <= 72) setValidation('')
                }} disabled={action.isPending} aria-describedby={description} className={`${inputClass} auth-password-input`} />}</Field>
                <button type="button" className="auth-password-toggle" aria-label={passwordVisible ? 'Hide password' : 'Show password'} aria-pressed={passwordVisible} disabled={action.isPending} onClick={() => setPasswordVisible(visible => !visible)}>
                  {passwordVisible ? <EyeOff aria-hidden="true" className="size-4" /> : <Eye aria-hidden="true" className="size-4" />}
                  <span>{passwordVisible ? 'Hide' : 'Show'}</span>
                </button>
              </div>
              {action.isError && <p role="alert" className="rounded-xl border border-destructive/30 bg-destructive/5 p-4 text-sm text-destructive">{errorMessage(action.error)}</p>}
              <Button type="submit" busy={action.isPending} className="w-full py-6">{action.isPending && <LoaderCircle aria-hidden="true" className="size-4 animate-spin" />}{action.isPending ? 'Please wait…' : registering ? 'Create account' : 'Sign in'}</Button>
              <p className="text-center text-sm text-muted-foreground">{registering ? 'Already have an account? ' : 'New to StockRescue? '}<Link to={registering ? '/sign-in' : '/sign-up'} className="font-medium text-primary underline-offset-4 hover:underline">{registering ? 'Sign in' : 'Create an account'}</Link></p>
            </form>
          )}
        </section>
      </main>
    </div>
  )
}

export function SignInPage() { return <AuthPage mode="sign-in" /> }
export function SignUpPage() { return <AuthPage mode="sign-up" /> }
