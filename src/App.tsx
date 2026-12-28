import { useEffect, useRef, useState } from 'react'
import { registerPlugin } from '@capacitor/core'

type Profile = { id: number; label: string }
type MuseProfilesPlugin = { openProfile(options: { profileId: number; profileLabel: string; profiles: Profile[] }): Promise<void> }
const MuseProfiles = registerPlugin<MuseProfilesPlugin>('MuseProfiles')
const profiles = Array.from({ length: 100 }, (_, i) => ({ id: i + 1, label: `Profil ${String(i + 1).padStart(2, '0')}` }))

export default function App() {
  const started = useRef(false)
  const [error, setError] = useState('')
  useEffect(() => {
    if (started.current) return
    started.current = true
    MuseProfiles.openProfile({ profileId: 1, profileLabel: 'Profil 01', profiles })
      .catch((reason) => setError(reason instanceof Error ? reason.message : 'Muse AI tidak dapat dibuka.'))
  }, [])
  return <main style={{ minHeight: '100dvh', display: 'grid', placeItems: 'center', background: '#10131c', color: '#fff', fontFamily: 'sans-serif', textAlign: 'center', padding: 24 }}>
    <div><div style={{ width: 58, height: 58, borderRadius: 18, display: 'grid', placeItems: 'center', margin: '0 auto 16px', background: '#7050e6', fontSize: 30, fontWeight: 800 }}>M</div><strong>Membuka Muse AI · Profil 01</strong><p style={{ color: '#a5a8b5', fontSize: 13 }}>{error || 'Menyiapkan akun...'}</p></div>
  </main>
}
