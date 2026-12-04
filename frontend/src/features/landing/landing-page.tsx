import { ArrowDown, ArrowUpRight, Boxes, ClipboardList, FileText, MapPinned, Package, Store, Truck, Users } from 'lucide-react'
import { BrandMark } from '@/components/brand-mark'
import { HeroFilm } from '@/components/hero-film'
import { JourneyDemo } from './journey-demo'

const chapters = [
  { id: 'the-problem', number: '01', label: 'The problem' },
  { id: 'connected-operations', number: '02', label: 'Connected operations' },
  { id: 'the-journey', number: '03', label: 'The journey' },
  { id: 'product-showcase', number: '04', label: 'Product showcase' },
  { id: 'the-mission', number: '05', label: 'The mission' },
]

const capabilities = [
  { number: '01', icon: Package, title: 'Catalog and lots', description: 'Maintain product records and lot details, including origin and source context.' },
  { number: '02', icon: Store, title: 'Stores and locations', description: 'Create stores and organize their storage zones and locations.' },
  { number: '03', icon: ClipboardList, title: 'Inventory', description: 'Record stock activity, review balances and reconcile quantities.' },
  { number: '04', icon: Truck, title: 'Manual stock transfers', description: 'Track requests, dispatches and receipts with quantities and custody history.' },
  { number: '05', icon: FileText, title: 'Data imports', description: 'Validate product files, review exact previews and activate confirmed runs.' },
  { number: '06', icon: Users, title: 'Team access', description: 'Invite teammates and assign scoped organization and store access.' },
]

export function LandingPage() {
  return (
    <div className="public-site public-site--cinematic">
      <a href="#home-content" className="skip-link">Skip to content</a>
      <header className="public-header public-header--cinematic">
        <div className="editorial-container public-header-inner">
          <a href="/" aria-label="StockRescue public site" className="brand-link"><BrandMark /></a>
          <nav aria-label="Public navigation" className="public-nav">
            <a href="/account" className="public-nav-link"><span className="public-nav-label-wide">Explore workspace</span><span className="public-nav-label-compact">Workspace</span></a>
            <a href="/sign-in" className="public-nav-action">Sign in</a>
          </nav>
        </div>
      </header>

      <main id="home-content" tabIndex={-1} className="landing-main landing-main--cinematic">
        <section className="landing-hero landing-hero--cinematic" aria-labelledby="welcome-title">
          <HeroFilm variant="full-bleed" />
          <div className="landing-hero-scrim" aria-hidden="true" />
          <div className="editorial-container landing-hero-inner">
            <div className="landing-copy landing-copy--cinematic">
              <p className="editorial-eyebrow"><span aria-hidden="true" />Fresh food. Clear operations.</p>
              <h1 id="welcome-title" className="landing-title">Good food.<br /><span>Better <em>decisions.</em></span></h1>
              <p className="landing-intro">Connect product records, store inventory, data imports and stock transfers in one workspace for daily food retail operations.</p>
              <div className="landing-actions">
                <a href="#product-showcase" className="landing-primary-action">Explore StockRescue<ArrowDown aria-hidden="true" className="size-4" /></a>
                <a href="/sign-up" className="landing-create-action">Create an account<ArrowUpRight aria-hidden="true" className="size-4" /></a>
                <a href="/sign-in" className="landing-secondary-action">Sign in</a>
              </div>
            </div>

            <nav aria-label="Landing page chapters" className="landing-chapters">
              {chapters.map(({ id, number, label }) => <a key={id} href={`#${id}`} className="landing-chapter-link">
                <span>{number}</span><span>{label}</span>
              </a>)}
            </nav>
          </div>
        </section>

        <section id="the-problem" className="story-chapter story-problem" aria-labelledby="problem-title">
          <div className="editorial-container story-problem-layout">
            <div className="story-marker" aria-hidden="true"><span>01</span><span className="story-marker-line" /></div>
            <div className="story-problem-copy story-reveal">
              <p className="editorial-eyebrow"><span aria-hidden="true" />The problem</p>
              <h2 id="problem-title" className="story-title">Food is too valuable <em>to waste.</em></h2>
              <p className="story-body">When product records, store stock and movement history sit in separate workflows, teams have to work harder to see what is moving and where it belongs.</p>
            </div>
            <p className="story-problem-aside story-reveal">A good decision starts with a clear record.</p>
          </div>
        </section>

        <section id="connected-operations" className="story-chapter story-operations" aria-labelledby="operations-title">
          <div className="editorial-container">
            <div className="story-operations-layout">
              <div className="story-marker story-marker--light" aria-hidden="true"><span>02</span><span className="story-marker-line" /></div>
              <div className="story-operations-copy story-reveal">
                <p className="editorial-eyebrow"><span aria-hidden="true" />Connected operations</p>
                <h2 id="operations-title" className="story-title">Keep the context <em>in motion.</em></h2>
                <p className="story-body">Product, place and movement belong to the same operational picture. StockRescue keeps those records within reach as work moves between teams.</p>
              </div>
              <div className="story-operations-illustration" role="group" aria-label="Product, store and movement records connected in one workflow">
                <div className="operations-thread" aria-hidden="true" />
                <div className="operations-beat story-reveal">
                  <span className="operations-beat-icon"><Boxes className="size-5" /></span>
                  <span className="operations-beat-label">Product</span>
                  <span className="operations-beat-detail">Identity and source</span>
                </div>
                <div className="operations-beat story-reveal">
                  <span className="operations-beat-icon"><MapPinned className="size-5" /></span>
                  <span className="operations-beat-label">Place</span>
                  <span className="operations-beat-detail">Store and location</span>
                </div>
                <div className="operations-beat story-reveal">
                  <span className="operations-beat-icon"><ClipboardList className="size-5" /></span>
                  <span className="operations-beat-label">Movement</span>
                  <span className="operations-beat-detail">Quantity and history</span>
                </div>
              </div>
            </div>
          </div>
        </section>

        <section id="the-journey" className="story-chapter story-journey" aria-labelledby="journey-title">
          <div className="editorial-container story-journey-layout">
            <div className="story-marker" aria-hidden="true"><span>03</span><span className="story-marker-line" /></div>
            <div className="story-journey-copy story-reveal">
              <p className="editorial-eyebrow"><span aria-hidden="true" />The journey</p>
              <h2 id="journey-title" className="story-title">A considered handoff, <em>store to store.</em></h2>
              <p className="story-body">A transfer has distinct steps: a request, a dispatch and a receipt. Each one records a different decision, quantity or change in custody.</p>
              <a className="story-text-link" href="/account">Explore the workspace<ArrowUpRight aria-hidden="true" className="size-4" /></a>
            </div>
            <figure className="story-journey-visual story-reveal">
              <img src="/media/landing-journey-still.webp" alt="Peaches moving through a sorting line" loading="lazy" decoding="async" />
              <figcaption><span>Sorting line, one step in the journey</span><span>03 / 05</span></figcaption>
            </figure>
          </div>
          <div className="editorial-container">
            <JourneyDemo />
          </div>
        </section>

        <section id="product-showcase" className="story-chapter story-showcase" aria-labelledby="showcase-title">
          <div className="editorial-container story-showcase-layout">
            <div className="story-marker" aria-hidden="true"><span>04</span><span className="story-marker-line" /></div>
            <div className="story-showcase-copy story-reveal">
              <p className="editorial-eyebrow"><span aria-hidden="true" />Product showcase</p>
              <h2 id="showcase-title" className="story-title">A clear trail for the work <em>between stores.</em></h2>
              <p className="story-body">One workspace for the records that support everyday food retail operations, with access shaped by each team member’s role.</p>
              <p className="story-roadmap-note"><span>Looking ahead</span>Demand forecasting and optimization are planned, not currently available.</p>
              <a className="story-text-link" href="/account">Explore workspace<ArrowUpRight aria-hidden="true" className="size-4" /></a>
            </div>
            <aside id="workspace-capabilities" className="story-capabilities" aria-labelledby="workspace-capabilities-title">
              <div className="story-capabilities-head">
                <div>
                  <p className="editorial-eyebrow"><span aria-hidden="true" />Workspace modules</p>
                  <h3 id="workspace-capabilities-title">The work, in one place.</h3>
                </div>
                <p className="story-showcase-summary">Six connected parts of everyday stock work, from product and lot records to team access.</p>
              </div>
              <div className="story-capability-list">
                {capabilities.map(({ number, icon: Icon, title, description }) => <article key={title} className="story-capability story-reveal">
                  <span className="story-capability-number">{number}</span>
                  <Icon aria-hidden="true" className="story-capability-icon size-5" />
                  <div><h4>{title}</h4><p>{description}</p></div>
                </article>)}
              </div>
            </aside>
          </div>
        </section>

        <section id="the-mission" className="story-chapter story-mission" aria-labelledby="mission-title">
          <div className="editorial-container story-mission-layout">
            <div className="story-marker story-marker--light" aria-hidden="true"><span>05</span><span className="story-marker-line" /></div>
            <div className="story-mission-copy story-reveal">
              <p className="editorial-eyebrow"><span aria-hidden="true" />The mission</p>
              <h2 id="mission-title" className="story-title">Good food deserves <em>a clear path.</em></h2>
              <p className="story-body">Give every product, quantity and handoff the attention it deserves.</p>
              <div className="landing-actions story-mission-actions">
                <a href="/sign-up" className="landing-primary-action">Create an account<ArrowUpRight aria-hidden="true" className="size-4" /></a>
                <a href="/sign-in" className="landing-secondary-action">Sign in</a>
              </div>
            </div>
            <div className="story-mission-signoff" aria-hidden="true"><BrandMark /></div>
          </div>
        </section>

        <footer className="public-footer public-footer--mission">
          <div className="editorial-container public-footer-inner">
            <a href="/" className="public-footer-brand" aria-label="StockRescue public site"><BrandMark /></a>
            <p className="public-footer-purpose">Careful stock operations, in one place.</p>
            <nav aria-label="Footer navigation" className="public-footer-nav">
              <a href="#product-showcase">Capabilities</a>
              <a href="/account">Workspace</a>
              <a href="/sign-up">Create account</a>
              <a href="/sign-in">Sign in</a>
            </nav>
          </div>
        </footer>
      </main>
    </div>
  )
}
