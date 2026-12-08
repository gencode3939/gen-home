import React, { useEffect, useState } from 'react';
import { ArrowLeft, ArrowRight, Clapperboard, Grid2X2, Home, QrCode, Smartphone, Tablet, Tv, Watch } from 'lucide-react';

const sections = [
  { id: 'home', label: 'Ana ekran', icon: Home },
  { id: 'apps', label: 'Uygulamalar', icon: Grid2X2 },
  { id: 'play', label: 'Gen Play', icon: Clapperboard },
  { id: 'pair', label: 'Telefon', icon: Smartphone },
];
const tileColors = ['mint', 'violet', 'amber', 'blue', 'rose', 'teal'];

export default function TvLauncher({ apps, bridge, paired, pairing, toast, onToast, onLaunch, onPair, onMode, renderMedia }) {
  const [tab, setTab] = useState('home');
  const [now, setNow] = useState(new Date());
  useEffect(() => {
    const timer = setInterval(() => setNow(new Date()), 30_000);
    return () => clearInterval(timer);
  }, []);
  const date = new Intl.DateTimeFormat('tr-TR', { weekday: 'long', day: 'numeric', month: 'long' }).format(now);
  const time = new Intl.DateTimeFormat('tr-TR', { hour: '2-digit', minute: '2-digit' }).format(now);
  const launchables = apps.slice(0, 8);

  const appTile = (app, index) => (
    <button className={`tv-home-app tile-${tileColors[index % tileColors.length]}`} key={app.packageName || index} onClick={() => onLaunch(app)} title={app.label}>
      <span className="tv-app-symbol">{app.icon ? <img src={`data:image/png;base64,${app.icon}`} alt=""/> : <Grid2X2 size={25} strokeWidth={1.7} />}</span>
      <b>{app.label}</b>
    </button>
  );

  return <div className="tv-screen tvos-shell">
    <div className="tv-background" />
    <div className="tvos-scene-glow" />
    <header className="tv-top">
      <div className="tv-brand"><div className="brand-mark"><span /></div><b>gen<span>home</span></b></div>
      <div className="tv-meta"><span>{bridge ? 'ANDROID TV' : 'GEN HOME TV'}</span><i /><span>{time}</span></div>
      <DevicePicker value="tv" onChange={onMode} />
    </header>

    <main className="tv-content tvos-content">
      {tab === 'home' && <>
        <section className="tvos-welcome">
          <div className="tvos-welcome-copy">
            <span className="live-tag"><span className="pulse" /> SENİN EVİN · TV</span>
            <div className="tvos-clock">{time}</div>
            <p className="tvos-date">{date}</p>
            <h1>İyi akşamlar<span>.</span></h1>
            <p className="tvos-subtitle">Ekranların ve evin, tek bir yerde.</p>
          </div>
          <div className="tvos-welcome-mark" aria-hidden="true"><div className="tvos-ring ring-one"/><div className="tvos-ring ring-two"/><div className="tvos-orb"><Tv size={44}/></div></div>
        </section>

        <section className="tvos-shelf" aria-label="Son kullanılan uygulamalar">
          <div className="tvos-section-head"><div><span className="panel-kicker">BU TV’DE YÜKLÜ</span><h2>Uygulamalar</h2></div><button className="tvos-text-button" onClick={() => setTab('apps')}>Tümünü gör <ArrowRight size={16}/></button></div>
          {launchables.length ? <div className="tvos-app-row">{launchables.map(appTile)}</div> : <div className="tvos-app-empty"><Grid2X2 size={20}/><span>{bridge ? 'Bu TV’de başlatılabilir uygulama bulunamadı.' : 'Gerçek uygulamalar, Android TV APK’sında görünür.'}</span></div>}
        </section>

        <section className="tvos-shortcuts" aria-label="Gen Home kısayolları">
          <button className="tvos-shortcut shortcut-play" onClick={() => setTab('play')}><span className="shortcut-icon"><Clapperboard size={21}/></span><span><small>KİŞİSEL MEDYA</small><b>Gen Play</b></span><ArrowRight size={17}/></button>
          <button className="tvos-shortcut shortcut-pair" onClick={() => setTab('pair')}><span className="shortcut-icon"><Smartphone size={21}/></span><span><small>TELEFONUNLA BAĞLAN</small><b>{paired ? 'Telefon eşleşti' : 'QR ile eşleştir'}</b></span><ArrowRight size={17}/></button>
        </section>
      </>}

      {tab === 'apps' && <section className="tv-apps-panel tvos-apps-page"><div className="tv-row-head"><div><span>BU CİHAZDA</span><h2>Uygulamalar</h2></div><button onClick={() => setTab('home')}><ArrowLeft size={17}/> Ana ekrana dön</button></div>{apps.length ? <div className="tv-app-grid">{apps.map(appTile)}</div> : <div className="tv-empty"><Grid2X2 size={23}/><b>{bridge ? 'Gösterilecek uygulama bulunamadı' : 'Uygulamalar Android TV’den yüklenince burada görünür'}</b><span>Yalnızca bu TV’deki gerçek, başlatılabilir uygulamalar gösterilir.</span></div>}</section>}
      {tab === 'play' && renderMedia()}
      {tab === 'pair' && <section className="tv-pair-panel tvos-pair-page">{pairing ? <><div className="qr-frame"><img src={pairing.qr} alt="Eşleştirme QR kodu"/></div><div><span className="panel-kicker">TELEFONUNLA TARA</span><h2>TV’ne bağlan.</h2><p>Telefonunda Gen Home’u açıp bu kodu tara. Eşleştirme isteğini telefonunda onayla.</p><button className="outline-button" onClick={onPair}><QrCode size={15}/> Kodu yenile</button></div></> : <><div className="qr-placeholder"><QrCode size={30}/></div><div><span className="panel-kicker">YEREL EŞLEŞTİRME</span><h2>Telefonunu bağla.</h2><p>Geçici eşleştirme bağlantısı yalnızca aynı yerel ağda açılır.</p><button className="button-primary" onClick={onPair}><QrCode size={16}/> QR kodu göster</button></div></>}</section>}
    </main>

    {toast && <div className="tv-inline-toast">{toast}</div>}
    <footer className="tv-bottom tvos-bottom"><nav className="tv-dock" aria-label="Gen Home TV menüsü">{sections.map(({ id, label, icon: Icon }) => <button key={id} className={tab === id ? 'active' : ''} onClick={() => setTab(id)} aria-label={label} title={label}><Icon size={19}/></button>)}</nav><span>OK SEÇ <i/> BACK GERİ</span></footer>
  </div>;
}

function DevicePicker({ value, onChange }) {
  return <div className="device-picker">{[['tv','TV ekranı',Tv],['tablet','Tablet',Tablet],['phone','Telefon',Smartphone],['watch','Saat',Watch]].map(([id,label,Icon]) => <button key={id} className={value === id ? 'active' : ''} onClick={() => onChange(id)} title={label}><Icon size={16}/><span>{label}</span></button>)}</div>;
}
