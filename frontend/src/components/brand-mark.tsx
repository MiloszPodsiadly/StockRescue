import { Leaf } from 'lucide-react'

export function BrandMark() {
  return <span className="brand-lockup" aria-hidden="true">
    <span className="brand-symbol"><Leaf className="size-5" strokeWidth={1.8} /></span>
    <span className="brand-wordmark">StockRescue<span className="brand-wordmark-dot">.</span></span>
  </span>
}
