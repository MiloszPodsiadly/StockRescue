import { Pause, Play } from 'lucide-react'
import { useCallback, useEffect, useRef, useState } from 'react'

type PlaybackState = 'poster' | 'playing' | 'paused' | 'unavailable'
type NetworkInformation = {
  saveData?: boolean
  addEventListener?: (type: 'change', listener: () => void) => void
  removeEventListener?: (type: 'change', listener: () => void) => void
}

export function HeroFilm({ variant = 'panel' }: { variant?: 'panel' | 'full-bleed' }) {
  const videoRef = useRef<HTMLVideoElement>(null)
  const [playbackState, setPlaybackState] = useState<PlaybackState>('poster')
  const [announcement, setAnnouncement] = useState('')

  const play = useCallback(async (announceFailure: boolean) => {
    const video = videoRef.current
    if (!video) return

    try {
      await video.play()
      setPlaybackState('playing')
      setAnnouncement('')
    } catch {
      setPlaybackState('poster')
      if (announceFailure) setAnnouncement('Film could not start. The still image remains available.')
    }
  }, [])

  useEffect(() => {
    const reducedMotion = window.matchMedia?.('(prefers-reduced-motion: reduce)')
    if (!reducedMotion) return
    const connection = (navigator as Navigator & { connection?: NetworkInformation }).connection
    let firstCheck = true

    const applyPreference = () => {
      const autoplayAllowed = !reducedMotion.matches && !connection?.saveData
      if (firstCheck) {
        firstCheck = false
        if (autoplayAllowed) void play(false)
        return
      }

      if (!autoplayAllowed) {
        videoRef.current?.pause()
        setPlaybackState('paused')
        setAnnouncement('Film paused to respect your motion or data preference.')
      }
    }

    applyPreference()
    reducedMotion.addEventListener('change', applyPreference)
    connection?.addEventListener?.('change', applyPreference)

    const pauseWhenHidden = () => {
      if (document.hidden && videoRef.current && !videoRef.current.paused) {
        videoRef.current.pause()
        setPlaybackState('paused')
      }
    }
    document.addEventListener('visibilitychange', pauseWhenHidden)

    return () => {
      reducedMotion.removeEventListener('change', applyPreference)
      connection?.removeEventListener?.('change', applyPreference)
      document.removeEventListener('visibilitychange', pauseWhenHidden)
    }
  }, [play])

  const togglePlayback = () => {
    const video = videoRef.current
    if (!video || playbackState === 'unavailable') return

    if (!video.paused) {
      video.pause()
      setPlaybackState('paused')
      setAnnouncement('Film paused.')
      return
    }

    void play(true)
  }

  return (
    <figure className={`landing-film${variant === 'full-bleed' ? ' landing-film--full-bleed' : ''}`} data-media-state={playbackState} aria-label="Documentary film of fresh produce moving through food operations">
      <img className="landing-film-poster" src="/media/landing-film-poster.webp" alt="" aria-hidden="true" />
      <video
        ref={videoRef}
        className="landing-film-video"
        poster="/media/landing-film-poster.webp"
        muted
        playsInline
        loop
        preload="none"
        aria-hidden="true"
        tabIndex={-1}
        onPlaying={() => setPlaybackState('playing')}
        onPause={() => setPlaybackState(current => current === 'playing' ? 'paused' : current)}
        onError={() => {
          setPlaybackState('unavailable')
          setAnnouncement('Film could not be loaded. The still image remains available.')
        }}
      >
        <source src="/media/landing-film-mobile.mp4" type="video/mp4" media="(max-width: 700px)" />
        <source src="/media/landing-film.webm" type="video/webm" media="(min-width: 701px)" />
        <source src="/media/landing-film.mp4" type="video/mp4" media="(min-width: 701px)" />
      </video>

      <div className="landing-film-shade" aria-hidden="true" />
      {variant === 'panel' && <div className="landing-film-heading" aria-hidden="true">
        <span>Field notes</span>
        <span>01 / 03</span>
      </div>}
      <figcaption className="landing-film-caption">
        <span className="landing-film-caption-text">From sorting to store floor</span>
        <button
          className="landing-film-toggle"
          type="button"
          onClick={togglePlayback}
          disabled={playbackState === 'unavailable'}
          aria-label={playbackState === 'playing' ? 'Pause hero film' : playbackState === 'unavailable' ? 'Hero film unavailable' : 'Play hero film'}
          aria-pressed={playbackState === 'playing'}
        >
          {playbackState === 'playing' ? <Pause aria-hidden="true" /> : <Play aria-hidden="true" />}
          <span>{playbackState === 'playing' ? 'Pause' : playbackState === 'unavailable' ? 'Still image' : 'Play film'}</span>
        </button>
      </figcaption>
      {announcement && <p className="sr-only" role="status" aria-live="polite" aria-atomic="true">{announcement}</p>}
    </figure>
  )
}
