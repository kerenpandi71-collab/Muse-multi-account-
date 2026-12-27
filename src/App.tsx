import { useEffect, useMemo, useRef, useState } from 'react'
import { registerPlugin } from '@capacitor/core'

type Profile = { id: number; label: string; email: string; note: string; status: 'Belum diatur' | 'Siap' | 'Jeda'; updatedAt: string }
type MuseProfilesPlugin = { openProfile(options: { profileId: number; profileLabel: string; profiles: { id: number; label: string }[] }): Promise<void> }
const MuseProfiles = registerPlugin<MuseProfilesPlugin>('MuseProfiles')
const KEY = 'muse-manager-profiles-v1'
const makeProfiles = (): Profile[] => Array.from({ length: 100 }, (_, i) => ({ id: i + 1, label: `Profil ${String(i + 1).padStart(2, '0')}`, email: '', note: '', status: 'Belum diatur', updatedAt: '' }))
const load = (): Profile[] => { try { const raw = localStorage.getItem(KEY); if (!raw) return makeProfiles(); const parsed = JSON.parse(raw); if (!Array.isArray(parsed)) return makeProfiles(); const defaults = makeProfiles(); return defaults.map(p => ({ ...p, ...(parsed.find((x: Profile) => x.id === p.id) || {}) })) } catch { return makeProfiles() } }
const dateText = (value: string) => value ? new Date(value).toLocaleDateString('id-ID', { day: 'numeric', month: 'short', year: 'numeric' }) : 'Belum pernah diubah'

export default function App() {
  const [profiles, setProfiles] = useState<Profile[]>(load)
  const [query, setQuery] = useState('')
  const [filter, setFilter] = useState('Semua')
  const [dark, setDark] = useState(true)
  const [selected, setSelected] = useState<Profile | null>(null)
  const [switcherOpen, setSwitcherOpen] = useState(false)
  const [activeTab, setActiveTab] = useState('Beranda')
  const importRef = useRef<HTMLInputElement>(null)
  useEffect(() => { localStorage.setItem(KEY, JSON.stringify(profiles)) }, [profiles])
  const ready = profiles.filter(p => p.status === 'Siap').length
  const paused = profiles.filter(p => p.status === 'Jeda').length
  const filtered = useMemo(() => profiles.filter(p => {
    const q = query.toLowerCase()
    const matches = !q || [p.label, p.email, p.note, String(p.id)].some(v => v.toLowerCase().includes(q))
    return matches && (filter === 'Semua' || p.status === filter)
  }), [profiles, query, filter])
  const openMuse = async (profile: Profile) => { try { await MuseProfiles.openProfile({ profileId: profile.id, profileLabel: profile.label, profiles: profiles.map(({ id, label }) => ({ id, label })) }) } catch (error) { alert(error instanceof Error ? error.message : 'Fitur WebView hanya tersedia di APK Android terbaru.') } }
  const save = (next: Profile) => { setProfiles(old => old.map(p => p.id === next.id ? { ...next, updatedAt: new Date().toISOString() } : p)); setSelected(null) }
  const exportData = () => { const blob = new Blob([JSON.stringify({ app: 'Muse Manager', version: 1, exportedAt: new Date().toISOString(), profiles }, null, 2)], { type: 'application/json' }); const url = URL.createObjectURL(blob); const a = document.createElement('a'); a.href = url; a.download = 'muse-manager-backup.json'; a.click(); URL.revokeObjectURL(url) }
  const importData = async (file?: File) => { if (!file) return; try { const data = JSON.parse(await file.text()); const incoming = Array.isArray(data) ? data : data.profiles; if (!Array.isArray(incoming)) throw new Error('Format cadangan tidak dikenali'); const defaults = makeProfiles(); setProfiles(defaults.map(p => ({ ...p, ...(incoming.find((x: Profile) => x.id === p.id) || {}) }))); alert('Cadangan berhasil dipulihkan.') } catch (e) { alert(e instanceof Error ? e.message : 'Gagal membaca file.') } if (importRef.current) importRef.current.value = '' }
  return <main className={dark ? 'app dark' : 'app light'}>
    <header className="topbar"><div className="brand"><div className="logo">M</div><div><strong>Muse Manager</strong><span>Pengelola profil pribadi</span></div></div><button className="icon-btn" onClick={() => setDark(!dark)} aria-label="Ganti tema">{dark ? '☀' : '☾'}</button></header>
    <section className="hero"><div><div className="eyebrow">RUANG KERJA</div><h1>Semua profil, <em>lebih teratur.</em></h1><p>Kelola catatan hingga 100 profil dalam satu dashboard.</p></div><div className="hero-mark">M<span>100</span></div></section>
    <section className="stats"><article><span>Total slot</span><strong>100</strong><small>Profil tersedia</small></article><article><span>Siap</span><strong>{ready}</strong><small>Ditandai manual</small></article><article><span>Jeda</span><strong>{paused}</strong><small>Ditandai manual</small></article></section>
    <section className="toolbar"><div className="section-heading"><div><div className="eyebrow">DAFTAR PROFIL</div><h2>Profil kamu</h2></div><span className="count">{filtered.length} / 100</span></div>
      <label className="search"><span>⌕</span><input value={query} onChange={e => setQuery(e.target.value)} placeholder="Cari nama, email, catatan..." /></label>
      <div className="filters">{['Semua','Belum diatur','Siap','Jeda'].map(x => <button key={x} className={filter === x ? 'filter active' : 'filter'} onClick={() => setFilter(x)}>{x}</button>)}</div>
    </section>
    <section className="grid">{filtered.map(p => <article className="profile-card" key={p.id}><button className="profile-open" onClick={() => openMuse(p)} aria-label={`Buka ${p.label}`}><div className="card-top"><div className="avatar">{String(p.id).padStart(2,'0')}</div><span className={'status s-' + (p.status === 'Siap' ? 'ready' : p.status === 'Jeda' ? 'pause' : 'empty')}>{p.status}</span></div><strong className="profile-name">{p.label}</strong><span className="email">{p.email || 'Ketuk untuk membuka Muse AI'}</span><span className="card-bottom"><span>{dateText(p.updatedAt)}</span><b>↗</b></span></button><button className="edit-shortcut" onClick={() => setSelected(p)} aria-label={`Edit ${p.label}`}>✎</button></article>)}</section>
    <section className="backup"><div><strong>Cadangan data</strong><p>Ekspor atau pulihkan catatan profil dalam format JSON.</p></div><div className="backup-actions"><button className="secondary" onClick={() => importRef.current?.click()}>Impor</button><button className="primary" onClick={exportData}>Ekspor JSON ↓</button><input ref={importRef} type="file" accept="application/json,.json" hidden onChange={e => importData(e.target.files?.[0])}/></div></section>
    <footer><span> MUSE MANAGER · VERSI 1.0</span><span>Data tersimpan di perangkat ini</span></footer>
    <nav className="bottom-nav" aria-label="Navigasi utama"><button className={activeTab === 'Beranda' ? 'nav-item active' : 'nav-item'} onClick={() => { setActiveTab('Beranda'); setSwitcherOpen(false); window.scrollTo({ top: 0, behavior: 'smooth' }) }}><span>⌂</span>Beranda</button><button className={activeTab === 'Pilih akun' ? 'nav-item active' : 'nav-item'} onClick={() => { setActiveTab('Pilih akun'); setSwitcherOpen(!switcherOpen) }}><span>⇄</span>Pilih akun</button><button className={activeTab === 'Cadangan' ? 'nav-item active' : 'nav-item'} onClick={() => { setActiveTab('Cadangan'); setSwitcherOpen(false); document.querySelector('.backup')?.scrollIntoView({ behavior: 'smooth', block: 'center' }) }}><span>▤</span>Cadangan</button></nav>
    {switcherOpen && <div className="switcher-panel"><div className="switcher-head"><strong>Pindah profil Muse</strong><button className="icon-btn" onClick={() => setSwitcherOpen(false)}>×</button></div><div className="switcher-track">{profiles.map(p => <button key={p.id} className="switcher-card" onClick={() => { setSwitcherOpen(false); openMuse(p) }}><b>{String(p.id).padStart(2,'0')}</b><span>{p.label}</span><small>{p.status}</small></button>)}</div><p>Geser daftar ke samping, lalu pilih akun untuk langsung membukanya.</p></div>}

    {selected && <div className="overlay" onMouseDown={e => { if (e.target === e.currentTarget) setSelected(null) }}><form className="modal" onSubmit={e => { e.preventDefault(); const f = new FormData(e.currentTarget); save({ ...selected, label: String(f.get('label')).trim() || `Profil ${selected.id}`, email: String(f.get('email')).trim(), note: String(f.get('note')).trim(), status: f.get('status') as Profile['status'] }) }}><div className="modal-head"><div><div className="eyebrow">EDIT SLOT {String(selected.id).padStart(2,'0')}</div><h2>Detail profil</h2></div><button type="button" className="icon-btn" onClick={() => setSelected(null)}>×</button></div><label>Nama / label<input name="label" defaultValue={selected.label} maxLength={60}/></label><label>Email pengenal (opsional)<input name="email" type="text" defaultValue={selected.email} maxLength={120} placeholder="contoh@email.com"/></label><label>Catatan<textarea name="note" defaultValue={selected.note} rows={3} maxLength={500} placeholder="Catatan pribadi, bukan password atau kode akses"/></label><label>Status manual<select name="status" defaultValue={selected.status}><option>Belum diatur</option><option>Siap</option><option>Jeda</option></select></label><div className="modal-actions"><button type="button" className="secondary" onClick={() => openMuse(selected)}>Buka Muse AI</button><button type="button" className="secondary" onClick={() => setSelected(null)}>Batal</button><button className="primary" type="submit">Simpan perubahan</button></div><p className="session-note">Sesi login profil ini disimpan terpisah di WebView Android, jika fitur Multi-Profile didukung oleh WebView perangkat.</p></form></div>}
    <div className="notice"><b>Catatan keamanan</b><span>Login dilakukan manual melalui situs resmi Muse dari Meta (muse.ai). Setiap slot memakai profil WebView terpisah; aplikasi tidak membaca atau menyimpan kata sandi maupun kode verifikasi. Jangan gunakan untuk melewati batas usia atau pembatasan layanan.</span></div>
  </main>
}