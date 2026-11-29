import { afterEach, expect, it, vi } from 'vitest'
import { ApiError, clearCsrf, csrf, errorMessage } from './client'
import { signIn, signOut } from './auth'
import type { components } from './schema'

const json = (body: unknown) => new Response(JSON.stringify(body), { headers: { 'Content-Type': 'application/json' } })
afterEach(() => { clearCsrf(); vi.unstubAllGlobals() })

it('shares one in-memory CSRF bootstrap across current-session writes and clears it at authentication boundaries', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(json({ token: 'before-login' }))
    .mockResolvedValueOnce(json({ token: 'login-token' }))
    .mockResolvedValueOnce(json({ id: 'user', email: 'operator@example.test', createdAt: '2026-10-30T00:00:00Z' }))
    .mockResolvedValueOnce(json({ token: 'authenticated-token' }))
    .mockResolvedValueOnce(new Response(null, { status: 204 }))
    .mockResolvedValueOnce(json({ token: 'after-logout' }))
  vi.stubGlobal('fetch', fetcher)
  const [one, two] = await Promise.all([csrf(), csrf()])
  expect(one).toEqual(two)
  expect(fetcher).toHaveBeenCalledTimes(1)
  await signIn({ email: 'operator@example.test', password: 'preserved-passphrase' })
  expect((await csrf()).header['X-CSRF-TOKEN']).toBe('authenticated-token')
  expect((await csrf()).header['X-CSRF-TOKEN']).toBe('authenticated-token')
  expect(fetcher).toHaveBeenCalledTimes(4)
  await signOut()
  expect((fetcher.mock.calls[4]?.[0] as Request).headers.get('X-CSRF-TOKEN')).toBe('authenticated-token')
  expect((await csrf()).header['X-CSRF-TOKEN']).toBe('after-logout')
  expect(localStorage.length).toBe(0)
})

it('discards a rejected CSRF value without retrying a write and never sends one after its caller aborts', async () => {
  const fetcher = vi.fn().mockResolvedValueOnce(json({ token: 'old-token' })).mockResolvedValueOnce(json({ token: 'fresh-token' }))
  vi.stubGlobal('fetch', fetcher)
  await csrf()
  new ApiError(new Response(null, { status: 403 }), { type: 'about:blank', title: 'Forbidden', status: 403, code: 'CSRF_INVALID', detail: 'Safe detail', correlationId: 'test-csrf' })
  expect((await csrf()).header['X-CSRF-TOKEN']).toBe('fresh-token')
  const controller = new AbortController()
  controller.abort()
  await expect(csrf(controller.signal)).rejects.toThrow()
  expect(fetcher).toHaveBeenCalledTimes(2)
})

it.each([
  ['AMBIGUOUS_LOT_IDENTITY', 409, 'manufacturer identity key'],
  ['GTIN_REVIEW_REQUIRED', 409, 'Review the current catalog matches'],
  ['IMPORT_CONFLICT', 409, 'Reload the run and review its current state'],
  ['IMPORT_STALE_PREVIEW', 409, 'review the current preview'],
  ['IMPORT_INVALID_TRANSITION', 409, 'actions currently available'],
  ['IMPORT_ACTIVATION_LIMIT', 422, 'complete physical opening must stay in one file'],
  ['IMPORT_SOURCE_IDENTITY_CONFLICT', 409, 'Correct the source identity or mapping'],
  ['IMPORT_RUN_EXPIRED', 409, 'Create a new import run'],
  ['IMPORT_CUTOVER_ALREADY_ACTIVATED', 409, 'recover its saved outcome'],
  ['IMPORT_CUTOVER_SAFETY_EVIDENCE_CHANGED', 409, 'Recount the complete store scope'],
  ['IMPORT_CUTOVER_INDEPENDENT_APPROVER_REQUIRED', 409, 'different authorized operator'],
  ['IMPORT_HISTORICAL_DATE_NOT_CLOSED', 422, 'fully closed store-local business date'],
  ['SERVICE_UNAVAILABLE', 503, 'Check the current run status before retrying'],
] satisfies Array<[components['schemas']['ApiProblem']['code'], number, string]>) (
  'gives safe next steps for %s without displaying server supplied detail', (code, status, guidance) => {
    const error = new ApiError(new Response(null, { status }), {
      type: 'about:blank', title: 'Conflict', status, code,
      detail: 'sensitive raw SQL or CSV payload must not be shown', correlationId: 'safe-test-reference',
    })

    const message = errorMessage(error)
    expect(message).toContain(guidance)
    expect(message).toContain(`Code: ${code}.`)
    expect(message).not.toContain('sensitive raw SQL or CSV payload')
  },
)
