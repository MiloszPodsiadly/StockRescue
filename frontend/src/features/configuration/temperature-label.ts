import type { Temperature } from '@/api/configuration'

const labels: Record<Temperature, string> = {
  AMBIENT: 'Ambient',
  CHILLED: 'Chilled',
  FROZEN: 'Frozen',
}

export function temperatureLabel(value: Temperature) {
  return labels[value] + ' (' + value + ')'
}
