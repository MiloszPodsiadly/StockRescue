import { ArrowLeft, ArrowRight, RotateCcw } from 'lucide-react'
import { useState } from 'react'

const stages = [
  {
    id: 'discover',
    label: 'Discover',
    origin: 120,
    transit: 0,
    destination: 20,
    crate: 'translate(286 258)',
    description: 'Start with example quantities: North Market has 120 units and Riverside Market has 20. This local illustration is not connected to inventory.',
    announcement: 'Discover: North Market has 120 example units, Riverside Market has 20, and none are in transit.',
    sceneDescription: 'The example crate is beside North Market before any transfer request.',
  },
  {
    id: 'review',
    label: 'Review',
    origin: 120,
    transit: 0,
    destination: 20,
    crate: 'translate(286 258)',
    description: 'Review an illustrative request to move 60 units. In StockRescue, approval is a separate operation; this demo does not approve a live transfer.',
    announcement: 'Review: a sample request proposes moving 60 units. Approval is a separate operation in StockRescue.',
    sceneDescription: 'A sample request for 60 units is under review; the crate remains at North Market.',
  },
  {
    id: 'dispatch',
    label: 'Dispatch',
    origin: 60,
    transit: 60,
    destination: 20,
    crate: 'translate(468 195)',
    description: 'The illustration places 60 units in transit. Dispatch in StockRescue is a separate authorized operation and is not triggered here.',
    announcement: 'Dispatch: 60 example units are shown in transit. The total remains 140 units.',
    sceneDescription: 'The sample crate is on the orange delivery vehicle between North Market and Riverside Market.',
  },
  {
    id: 'receive',
    label: 'Receive',
    origin: 60,
    transit: 0,
    destination: 80,
    crate: 'translate(684 258)',
    description: 'The illustration moves 60 units into Riverside Market. Actual receipt is a separate operation in StockRescue.',
    announcement: 'Receive: Riverside Market is shown with 80 units and none in transit. Actual receipt is a separate operation in StockRescue.',
    sceneDescription: 'The sample crate has reached Riverside Market; the example destination quantity is now 80 units.',
  },
] as const

export function JourneyDemo() {
  const [stageIndex, setStageIndex] = useState(0)
  const stage = stages[stageIndex]

  return (
    <section className="journey-demo" aria-labelledby="journey-demo-title" aria-describedby="journey-demo-disclaimer" data-stage={stage.id}>
      <header className="journey-demo-header">
        <div>
          <p className="journey-demo-eyebrow"><span aria-hidden="true" />Illustrative journey</p>
          <h3 id="journey-demo-title">A crate between two stores</h3>
        </div>
        <p id="journey-demo-disclaimer" className="journey-demo-disclaimer">Sample data · local only · no inventory changes</p>
      </header>

      <svg className="journey-demo-scene" viewBox="0 0 1000 380" role="img" aria-labelledby="journey-scene-title journey-scene-description">
        <title id="journey-scene-title">Example transfer between North Market and Riverside Market</title>
        <desc id="journey-scene-description">{stage.sceneDescription}</desc>
        <rect className="journey-scene-paper" width="1000" height="380" rx="18" />
        <path className="journey-route-bed" d="M286 316 C390 350 610 350 714 316" />
        <path className="journey-route-line" d="M286 316 C390 350 610 350 714 316" />
        <circle className="journey-route-stop" cx="286" cy="316" r="5" />
        <circle className="journey-route-stop" cx="714" cy="316" r="5" />

        <g transform="translate(82 98)" aria-hidden="true">
          <path className="journey-store-roof" d="M0 62 22 22h180l22 40z" />
          <rect className="journey-store-wall" x="12" y="62" width="200" height="154" rx="3" />
          <path className="journey-store-awning" d="M12 82h200v25H12z" />
          <path className="journey-store-awning-stripes" d="M42 82v25m40-25v25m40-25v25m40-25v25m40-25v25" />
          <rect className="journey-store-window" x="31" y="128" width="55" height="55" rx="2" />
          <rect className="journey-store-door" x="109" y="122" width="48" height="94" rx="2" />
          <circle className="journey-store-detail" cx="146" cy="171" r="2.5" />
          <rect className="journey-store-window" x="176" y="128" width="22" height="55" rx="2" />
        </g>

        <g transform="translate(676 98)" aria-hidden="true">
          <path className="journey-store-roof" d="M0 62 22 22h180l22 40z" />
          <rect className="journey-store-wall" x="12" y="62" width="200" height="154" rx="3" />
          <path className="journey-store-awning" d="M12 82h200v25H12z" />
          <path className="journey-store-awning-stripes" d="M42 82v25m40-25v25m40-25v25m40-25v25m40-25v25" />
          <rect className="journey-store-window" x="25" y="128" width="30" height="55" rx="2" />
          <rect className="journey-store-door" x="70" y="122" width="48" height="94" rx="2" />
          <circle className="journey-store-detail" cx="107" cy="171" r="2.5" />
          <rect className="journey-store-window" x="140" y="128" width="55" height="55" rx="2" />
        </g>

        <g className="journey-delivery-vehicle" transform="translate(408 232)" aria-hidden="true">
          <path className="journey-vehicle-body" d="M0 14h93V0h37l28 30v43H0z" />
          <path className="journey-vehicle-window" d="M101 8h24l18 20h-42z" />
          <rect className="journey-vehicle-detail" x="12" y="26" width="68" height="31" rx="3" />
          <circle className="journey-vehicle-wheel" cx="35" cy="73" r="13" />
          <circle className="journey-vehicle-wheel" cx="129" cy="73" r="13" />
          <circle className="journey-vehicle-hub" cx="35" cy="73" r="4" />
          <circle className="journey-vehicle-hub" cx="129" cy="73" r="4" />
        </g>

        <g className="journey-demo-crate" transform={stage.crate} aria-hidden="true">
          <path className="journey-crate-shadow" d="M-8 43h66l-8 8H-16z" />
          <path className="journey-crate-body" d="M0 6h44v34H0z" />
          <path className="journey-crate-top" d="m0 6 8-7h44l-8 7z" />
          <path className="journey-crate-lines" d="M8 8v29m12-29v29m12-29v29m12-29v29" />
        </g>

        <text className="journey-scene-label" x="194" y="348" textAnchor="middle">North Market</text>
        <text className="journey-scene-label" x="800" y="348" textAnchor="middle">Riverside Market</text>
      </svg>

      <div className="journey-demo-summary">
        <div className="journey-demo-stage-copy">
          <p className="journey-demo-stage-count">Stage {String(stageIndex + 1).padStart(2, '0')} / 04</p>
          <h4>{stage.label}</h4>
          <p>{stage.description}</p>
          <p className="journey-demo-live" role="status" aria-live="polite" aria-atomic="true">{stage.announcement}</p>
        </div>

        <div className="journey-demo-balance" role="group" aria-label="Illustrative stock balance">
          <dl>
            <div><dt>North Market</dt><dd><span>{stage.origin}</span> units</dd></div>
            <div><dt>In transit</dt><dd><span>{stage.transit}</span> units</dd></div>
            <div><dt>Riverside Market</dt><dd><span>{stage.destination}</span> units</dd></div>
          </dl>
          <p className="journey-demo-total"><span>Accounted for in this example</span><strong>{stage.origin + stage.transit + stage.destination} units</strong></p>
        </div>
      </div>

      <ol className="journey-demo-steps" aria-label="Demonstration stages">
        {stages.map((item, index) => <li key={item.id} aria-current={index === stageIndex ? 'step' : undefined}>
          <span>{String(index + 1).padStart(2, '0')}</span><span>{item.label}</span>
        </li>)}
      </ol>

      <div className="journey-demo-controls" role="group" aria-label="Journey demonstration controls">
        <button type="button" className="journey-demo-control" onClick={() => setStageIndex(index => Math.max(0, index - 1))} disabled={stageIndex === 0}>
          <ArrowLeft aria-hidden="true" className="size-4" /><span>Previous</span>
        </button>
        <button type="button" className="journey-demo-control journey-demo-reset" onClick={() => setStageIndex(0)}>
          <RotateCcw aria-hidden="true" className="size-4" /><span>Reset demo</span>
        </button>
        <button type="button" className="journey-demo-control" onClick={() => setStageIndex(index => Math.min(stages.length - 1, index + 1))} disabled={stageIndex === stages.length - 1}>
          <span>Next</span><ArrowRight aria-hidden="true" className="size-4" />
        </button>
      </div>
    </section>
  )
}
