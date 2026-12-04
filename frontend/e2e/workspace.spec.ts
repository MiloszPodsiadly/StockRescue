import { expect, test, type Page } from '@playwright/test'

async function expectBusinessLanding(page: Page) {
  await expect(page.getByRole('heading', { name: /Good food\.\s*Better decisions\./ })).toBeVisible()
  await expect(page.locator('meta[name="description"]')).toHaveAttribute('content', 'Connect product and lot records, stores, inventory, manual stock transfers, data imports and team access in one food retail operations workspace.')
  await expect(page).toHaveTitle('Good food. Better decisions. · StockRescue')
  await expect(page.getByRole('heading', { name: /Backend (available|unavailable)/ })).toHaveCount(0)
  await expect(page.locator('.journey-demo').getByRole('status')).toContainText('Discover:')
}

test('business landing page is keyboard accessible and fits a narrow viewport', async ({ page }) => {
  test.skip(process.env.EXPECT_COLD_START === 'unavailable')
  await page.goto('/')
  await expectBusinessLanding(page)
  const heroVideo = page.locator('.landing-film-video')
  await expect.poll(() => heroVideo.evaluate(element => !(element as HTMLVideoElement).paused)).toBe(true)
  await expect.poll(() => heroVideo.evaluate(element => new URL((element as HTMLVideoElement).currentSrc).pathname)).toContain('landing-film.webm')
  await page.screenshot({ path: '../.tools/screenshots/workspace-desktop.png', fullPage: true })
  await page.setViewportSize({ width: 320, height: 800 })
  await expectBusinessLanding(page)
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await page.screenshot({ path: '../.tools/screenshots/workspace-mobile.png', fullPage: true })
  await page.keyboard.press('Tab')
  await expect(page.getByRole('link', { name: 'Skip to content' })).toBeFocused()
})

test('landing composition remains usable on a 2560px display and landscape mobile', async ({ page }) => {
  test.skip(process.env.EXPECT_COLD_START === 'unavailable')
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/')
  await expectBusinessLanding(page)

  for (const viewport of [
    { width: 2560, height: 1440 },
    { width: 844, height: 390 },
    { width: 390, height: 844 },
  ]) {
    await page.setViewportSize(viewport)
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `landing overflows at ${viewport.width}x${viewport.height}`).toBe(true)
    await expect(page.getByRole('heading', { name: /Good food\.\s*Better decisions\./ })).toBeVisible()
    await expect(page.getByRole('navigation', { name: 'Public navigation' }).getByRole('link', { name: 'Sign in' })).toBeVisible()
    await expect(page.locator('.landing-film-poster')).toBeVisible()
  }
})

test('hero film plays the local MP4 fallback when the WebM request fails', async ({ page }) => {
  await page.route('**/media/landing-film.webm', route => route.abort())
  await page.goto('/')
  const video = page.locator('.landing-film-video')
  await expect.poll(() => video.evaluate(element => new URL((element as HTMLVideoElement).currentSrc).pathname)).toContain('landing-film.mp4')
  await expect.poll(() => video.evaluate(element => !(element as HTMLVideoElement).paused)).toBe(true)
})

test('hero film honors reduced motion and uses the mobile cut after explicit playback', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  const mediaRequests: string[] = []
  page.on('request', request => {
    if (/\/media\/landing-film(?:-mobile)?\.(?:mp4|webm)$/.test(new URL(request.url()).pathname)) mediaRequests.push(request.url())
  })

  await page.goto('/')
  const video = page.locator('.landing-film-video')
  await expect(page.getByRole('button', { name: 'Play hero film' })).toBeVisible()
  expect(await video.evaluate(element => (element as HTMLVideoElement).paused)).toBe(true)
  expect(mediaRequests).toEqual([])

  await page.getByRole('button', { name: 'Play hero film' }).click()
  await expect(page.getByRole('button', { name: 'Pause hero film' })).toBeVisible()
  await expect.poll(() => video.evaluate(element => new URL((element as HTMLVideoElement).currentSrc).pathname)).toContain('landing-film-mobile.mp4')
  await expect.poll(() => video.evaluate(element => !(element as HTMLVideoElement).paused)).toBe(true)
})

test('hero film waits for an explicit choice on data-saving connections', async ({ page }) => {
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'connection', {
      configurable: true,
      value: { saveData: true, addEventListener() {}, removeEventListener() {} },
    })
  })
  const mediaRequests: string[] = []
  page.on('request', request => {
    if (/\/media\/landing-film(?:-mobile)?\.(?:mp4|webm)$/.test(new URL(request.url()).pathname)) mediaRequests.push(request.url())
  })

  await page.goto('/')
  await expect(page.getByRole('button', { name: 'Play hero film' })).toBeVisible()
  expect(await page.locator('.landing-film-video').evaluate(element => (element as HTMLVideoElement).paused)).toBe(true)
  expect(mediaRequests).toEqual([])
})

test('hero film keeps its poster and announces an unavailable local video', async ({ page }) => {
  await page.route(url => /\/media\/landing-film(?:-mobile)?\.(?:mp4|webm)$/.test(url.pathname), route => route.abort())
  await page.goto('/')

  await expect(page.locator('.landing-film')).toHaveAttribute('data-media-state', 'unavailable')
  await expect(page.locator('.landing-film-poster')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Hero film unavailable' })).toBeDisabled()
  await expect(page.locator('.landing-film').getByRole('status')).toHaveText('Film could not be loaded. The still image remains available.')
})

test('landing calls to action reach the product showcase and account routes', async ({ page }) => {
  await page.goto('/')
  await expect(page.getByRole('navigation', { name: 'Public navigation' }).getByRole('link', { name: 'Explore workspace' })).toHaveAttribute('href', '/account')
  await page.getByRole('link', { name: 'Explore StockRescue' }).click()
  await expect(page).toHaveURL(/#product-showcase$/)
  await expect(page.getByRole('heading', { name: /A clear trail for the work between stores/ })).toBeInViewport()

  await page.goto('/')
  await page.getByRole('navigation', { name: 'Public navigation' }).getByRole('link', { name: 'Sign in' }).click()
  await expect(page).toHaveURL(/\/sign-in$/)
  await expect(page.getByRole('heading', { name: 'Sign in', exact: true })).toBeVisible()
  await expect(page.locator('meta[name="description"]')).toHaveAttribute('content', 'Sign in to your StockRescue account to access its assigned organizations and stores.')

  await page.goto('/')
  await page.locator('.landing-hero').getByRole('link', { name: 'Create an account' }).click()
  await expect(page).toHaveURL(/\/sign-up$/)
  await expect(page.getByRole('heading', { name: 'Create your account' })).toBeVisible()
  await expect(page.locator('meta[name="description"]')).toHaveAttribute('content', 'Create a StockRescue account. Organization and store access are assigned separately.')
})

test('product showcase accurately presents live modules, roadmap status and share metadata', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/')

  const showcase = page.locator('#product-showcase')
  const capabilities = page.locator('#workspace-capabilities')
  await expect(showcase.getByRole('heading', { name: /A clear trail for the work between stores/ })).toBeVisible()
  await expect(capabilities.getByRole('heading', { name: 'The work, in one place.' })).toBeVisible()
  await expect(capabilities.getByText('Six connected parts of everyday stock work, from product and lot records to team access.')).toBeVisible()
  for (const title of ['Catalog and lots', 'Stores and locations', 'Inventory', 'Manual stock transfers', 'Data imports', 'Team access']) {
    await expect(capabilities.getByRole('heading', { name: title, exact: true })).toBeVisible()
  }
  await expect(showcase.getByText('Demand forecasting and optimization are planned, not currently available.')).toBeVisible()

  await expect(page.locator('meta[property="og:title"]')).toHaveAttribute('content', await page.title())
  await expect(page.locator('meta[property="og:description"]')).toHaveAttribute('content', await page.locator('meta[name="description"]').getAttribute('content') ?? '')
  await expect(page.locator('meta[name="twitter:card"]')).toHaveAttribute('content', 'summary_large_image')
  await expect(page.locator('meta[name="twitter:title"]')).toHaveAttribute('content', await page.title())
  await expect(page.locator('meta[name="twitter:description"]')).toHaveAttribute('content', await page.locator('meta[name="description"]').getAttribute('content') ?? '')
  const previewImage = new URL(await page.locator('meta[property="og:image"]').getAttribute('content') ?? '', page.url())
  expect(previewImage.origin).toBe(new URL(page.url()).origin)
  expect(previewImage.pathname).toBe('/media/landing-film-poster.webp')
  await expect(page.locator('meta[name="twitter:image"]')).toHaveAttribute('content', previewImage.href)
  const imageResponse = await page.request.get(previewImage.href)
  expect(imageResponse.ok()).toBe(true)
  expect(imageResponse.headers()['content-type']).toContain('image/webp')

  const links = await page.locator('a[href]').evaluateAll(anchors => anchors.map(anchor => anchor.getAttribute('href') ?? ''))
  for (const href of links) {
    expect(href).not.toBe('')
    const target = new URL(href, page.url())
    expect(target.origin).toBe(new URL(page.url()).origin)
    if (target.hash) expect(await page.locator(target.hash).count()).toBe(1)
  }
  const footer = page.getByRole('navigation', { name: 'Footer navigation' })
  await expect(footer.getByRole('link', { name: 'Capabilities' })).toHaveAttribute('href', '#product-showcase')
  await expect(footer.getByRole('link', { name: 'Workspace' })).toHaveAttribute('href', '/account')
  await expect(footer.getByRole('link', { name: 'Create account' })).toHaveAttribute('href', '/sign-up')
  await expect(footer.getByRole('link', { name: 'Sign in' })).toHaveAttribute('href', '/sign-in')
  const mission = page.locator('#the-mission')
  await expect(mission.getByRole('heading', { name: 'Good food deserves a clear path.' })).toBeVisible()
  await expect(mission.getByRole('link', { name: 'Create an account' })).toHaveAttribute('href', '/sign-up')
  await expect(mission.getByRole('link', { name: 'Sign in' })).toHaveAttribute('href', '/sign-in')

  await page.setViewportSize({ width: 1280, height: 900 })
  await showcase.screenshot({ path: '../.tools/screenshots/sr007-p09-showcase-desktop.png', animations: 'disabled' })
  await page.setViewportSize({ width: 320, height: 800 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  await showcase.screenshot({ path: '../.tools/screenshots/sr007-p09-showcase-mobile.png', animations: 'disabled' })

  await page.getByRole('navigation', { name: 'Public navigation' }).getByRole('link', { name: 'Sign in' }).click()
  await expect(page).toHaveURL(/\/sign-in$/)
  await expect(page.locator('meta[property="og:title"]')).toHaveAttribute('content', 'Sign in · StockRescue')
  await expect(page.locator('meta[property="og:description"]')).toHaveAttribute('content', 'Sign in to your StockRescue account to access its assigned organizations and stores.')
  await expect(page.locator('meta[name="twitter:title"]')).toHaveAttribute('content', 'Sign in · StockRescue')
  await expect(page.locator('meta[name="twitter:description"]')).toHaveAttribute('content', 'Sign in to your StockRescue account to access its assigned organizations and stores.')
})

test('editorial chapters support keyboard, history, resizing and reduced motion', async ({ page }) => {
  await page.emulateMedia({ reducedMotion: 'reduce' })
  await page.goto('/')

  const chapters = page.getByRole('navigation', { name: 'Landing page chapters' })
  const chapterTargets = ['the-problem', 'connected-operations', 'the-journey', 'product-showcase', 'the-mission']
  await expect(chapters.getByRole('link')).toHaveCount(chapterTargets.length)
  for (const target of chapterTargets) {
    await expect(chapters.getByRole('link', { name: new RegExp(target.replaceAll('-', ' ').replace(/^./, letter => letter.toUpperCase())) })).toHaveAttribute('href', `#${target}`)
  }

  const problemLink = chapters.getByRole('link', { name: 'The problem' })
  await problemLink.focus()
  await page.keyboard.press('Enter')
  await expect(page).toHaveURL(/#the-problem$/)
  await expect(page.getByRole('heading', { name: /Food is too valuable to waste/ })).toBeInViewport()

  await chapters.getByRole('link', { name: 'The journey' }).click()
  await expect(page).toHaveURL(/#the-journey$/)
  await expect(page.getByRole('heading', { name: /A considered handoff/ })).toBeInViewport()
  const journeyStill = page.locator('.story-journey-visual img')
  await expect(journeyStill).toHaveAttribute('src', '/media/landing-journey-still.webp')
  await expect.poll(() => journeyStill.evaluate(element => (element as HTMLImageElement).naturalWidth)).toBeGreaterThan(0)
  await page.goBack()
  await expect(page).toHaveURL(/#the-problem$/)
  await page.goForward()
  await expect(page).toHaveURL(/#the-journey$/)

  await page.setViewportSize({ width: 320, height: 800 })
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  expect(await page.locator('.story-marker-line').first().evaluate(element => getComputedStyle(element).animationName)).toBe('none')
  await page.evaluate(() => window.scrollTo(0, document.documentElement.scrollHeight))
  await expect(page.getByRole('heading', { name: /Good food deserves a clear path/ })).toBeInViewport()
  await page.evaluate(() => window.scrollTo(0, 0))
  await expect(page.getByRole('heading', { name: /Good food\.\s*Better decisions\./ })).toBeInViewport()
})

test('store-to-store journey stays local and usable on a narrow screen', async ({ page }) => {
  await page.setViewportSize({ width: 320, height: 800 })
  await page.emulateMedia({ reducedMotion: 'reduce' })
  const apiRequests: string[] = []
  page.on('request', request => {
    if (new URL(request.url()).pathname.startsWith('/api/')) apiRequests.push(request.url())
  })

  await page.goto('/')
  const demo = page.getByRole('region', { name: 'A crate between two stores' })
  await demo.scrollIntoViewIfNeeded()
  await expect(demo.getByText('Sample data · local only · no inventory changes')).toBeVisible()
  await expect(demo.getByRole('img', { name: /Example transfer between North Market and Riverside Market/ })).toBeVisible()
  await expect(demo.locator('canvas')).toHaveCount(0)
  const next = demo.getByRole('button', { name: 'Next' })
  await next.focus()
  await page.keyboard.press('Enter')
  await expect(demo.getByRole('heading', { name: 'Review' })).toBeVisible()
  await next.click()
  await expect(demo.getByRole('heading', { name: 'Dispatch' })).toBeVisible()
  await expect(demo.getByRole('status')).toContainText('60 example units are shown in transit')
  await expect(demo.getByText('140 units', { exact: true })).toBeVisible()
  await next.click()
  await expect(demo.getByRole('heading', { name: 'Receive' })).toBeVisible()
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth)).toBe(true)
  expect(apiRequests).toEqual([])
})

test('landing film and route bundle are not requested on sign-in or workspace routes', async ({ page }) => {
  const landingRequests: string[] = []
  page.on('request', request => {
    if (/\/media\/landing-film(?:-mobile)?\.(?:mp4|webm)$|\/features\/landing\/landing-page|\/assets\/landing-page-/.test(new URL(request.url()).pathname)) landingRequests.push(request.url())
  })

  await page.goto('/sign-in')
  await expect(page.getByRole('heading', { name: 'Sign in', exact: true })).toBeVisible()
  await page.goto('/organizations/00000000-0000-0000-0000-000000000001/stores')
  await expect(page.getByRole('link', { name: 'Public site' })).toBeVisible()
  await page.goto('/organizations/00000000-0000-0000-0000-000000000001/data-imports/runs/00000000-0000-0000-0000-000000000002')
  await expect(page.locator('#root')).not.toBeEmpty()
  await page.goto('/organizations/00000000-0000-0000-0000-000000000001/transfers/00000000-0000-0000-0000-000000000003')
  await expect(page.locator('#root')).not.toBeEmpty()
  expect(landingRequests).toEqual([])
})

test('landing page remains business focused when readiness is unavailable', async ({ page }) => {
  let readinessRequests = 0
  await page.route('**/api/health/readiness', route => {
    readinessRequests += 1
    return route.abort('connectionrefused')
  })
  await page.goto('/')
  const readinessStatus = await page.evaluate(async () => {
    try { return (await fetch('/api/health/readiness')).status } catch { return 0 }
  })
  expect(readinessStatus).toBe(0)
  expect(readinessRequests).toBe(1)
  await expectBusinessLanding(page)
})

test('landing page stays business focused when readiness returns an invalid payload', async ({ page }) => {
  await page.route('**/api/health/readiness', route => route.fulfill({
    status: 200,
    contentType: 'application/json',
    body: '{"status":"UP","components":{"db":{"status":"DOWN"}}}',
  }))
  await page.goto('/')
  const readiness = await page.evaluate(async () => {
    const response = await fetch('/api/health/readiness')
    return { status: response.status, payload: await response.json() }
  })
  expect(readiness.status).toBe(200)
  expect(readiness.payload.components.db.status).toBe('DOWN')
  await expectBusinessLanding(page)
})

test('cold-start with a missing optional integration still reports database readiness', async ({ page }) => {
  test.skip(process.env.EXPECT_COLD_START !== 'ready')
  await page.goto('/')
  await expectBusinessLanding(page)
  expect(await page.evaluate(async () => (await fetch('/api/health/readiness')).status)).toBe(200)
  expect(await page.evaluate(async () => (await fetch('/api/health/integration')).status)).toBe(503)
  await expect(page.getByText(/integrations? healthy/i)).toHaveCount(0)
})

test('cold-start without a backend still serves the business landing page', async ({ page }) => {
  test.skip(process.env.EXPECT_COLD_START !== 'unavailable')
  const response = await page.goto('/')
  expect(response?.status()).toBe(200)
  await expectBusinessLanding(page)
  const readinessStatus = await page.evaluate(async () => {
    try { return (await fetch('/api/health/readiness')).status } catch { return 0 }
  })
  expect(readinessStatus).toBeGreaterThanOrEqual(500)
})
