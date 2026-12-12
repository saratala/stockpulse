import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { AlertTriangle, CheckCircle2, ChevronDown, Clock, Loader2, Radar as RadarIcon, RefreshCw, WifiOff } from 'lucide-react';
import {
  fetchGoFinStatus,
  flattenRadars,
  GOFIN_SITE_BASE,
  GoFinRadar,
  GoFinStatus,
  requestGoFinRefresh,
} from '../services/gofin';

const SYMBOL_PATTERN = /^[A-Z][A-Z0-9.-]{0,9}$/;
// Where each GoFin radar renders its ticker symbols.
const SYMBOL_SELECTORS = 'td.symbol, td.ticker, .ticker-cell, .symbol-btn';
const LINK_CLASS = 'sp-open-analysis';

/**
 * Adds a small "open in StockPulse" link next to every ticker in a GoFin page. The page is
 * served same-origin, so we can reach into it; its own click handlers are left alone.
 */
const attachTickerLinks = (doc: Document, open: (symbol: string) => void) => {
  if (!doc.getElementById('sp-open-style')) {
    const style = doc.createElement('style');
    style.id = 'sp-open-style';
    style.textContent = `.${LINK_CLASS}{margin-left:6px;font-size:.8em;font-weight:600;text-decoration:none;color:#818cf8;opacity:.6;cursor:pointer}
.${LINK_CLASS}:hover{opacity:1;text-decoration:underline}`;
    doc.head?.appendChild(style);
  }
  doc.querySelectorAll<HTMLElement>(SYMBOL_SELECTORS).forEach((el) => {
    if (el.dataset.spLinked) return;
    el.dataset.spLinked = '1';
    const symbol = (el.textContent || '').trim().split(/\s+/)[0];
    if (!SYMBOL_PATTERN.test(symbol)) return;
    const link = doc.createElement('a');
    link.className = LINK_CLASS;
    link.href = `/analysis/${encodeURIComponent(symbol)}`;
    link.textContent = '↗';
    link.title = `Open ${symbol} in StockPulse`;
    link.addEventListener('click', (event) => {
      event.preventDefault();
      event.stopPropagation();
      open(symbol);
    });
    if (el.tagName === 'BUTTON') {
      el.insertAdjacentElement('afterend', link);
    } else {
      el.appendChild(link);
    }
  });
};

const formatTime = (iso?: string | null) => {
  if (!iso) return '';
  const date = new Date(iso);
  return Number.isNaN(date.getTime())
    ? ''
    : date.toLocaleString(undefined, { weekday: 'short', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit' });
};

type Pill = { tone: 'ok' | 'busy' | 'bad' | 'off'; label: string };

const pillFor = (status: GoFinStatus | null): Pill | null => {
  if (!status) return null;
  const state = status.runner?.state;
  if (!status.runnerOnline) return { tone: 'off', label: 'Runner offline' };
  if (state === 'running' || status.runRequested) return { tone: 'busy', label: 'Updating…' };
  if (state === 'failed') return { tone: 'bad', label: 'Last run had errors' };
  return { tone: 'ok', label: 'Up to date' };
};

const PILL_STYLE: Record<Pill['tone'], string> = {
  ok: 'bg-emerald-500/15 text-emerald-300 border-emerald-500/30',
  busy: 'bg-indigo-500/15 text-indigo-300 border-indigo-500/30',
  bad: 'bg-amber-500/15 text-amber-300 border-amber-500/30',
  off: 'bg-slate-500/15 text-slate-300 border-slate-500/30',
};

const PillIcon = ({ tone }: { tone: Pill['tone'] }) => {
  if (tone === 'busy') return <Loader2 className="w-3.5 h-3.5 animate-spin" />;
  if (tone === 'bad') return <AlertTriangle className="w-3.5 h-3.5" />;
  if (tone === 'off') return <WifiOff className="w-3.5 h-3.5" />;
  return <CheckCircle2 className="w-3.5 h-3.5" />;
};

/** GoFin's end-of-day market radars, embedded with StockPulse navigation and run controls. */
const Radars = () => {
  const { radarId } = useParams<{ radarId?: string }>();
  const navigate = useNavigate();
  const [status, setStatus] = useState<GoFinStatus | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [refreshMessage, setRefreshMessage] = useState<string | null>(null);
  const [requesting, setRequesting] = useState(false);
  const [showLog, setShowLog] = useState(false);
  const iframeRef = useRef<HTMLIFrameElement>(null);
  const observerRef = useRef<MutationObserver | null>(null);

  const loadStatus = useCallback(async () => {
    try {
      setStatus(await fetchGoFinStatus());
      setLoadError(null);
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : 'Could not load GoFin status');
    }
  }, []);

  const busy = !!status && (status.runner?.state === 'running' || status.runRequested);

  // Poll quickly while a run is in progress, slowly otherwise.
  useEffect(() => {
    loadStatus();
    const timer = window.setInterval(loadStatus, busy ? 5000 : 60000);
    return () => window.clearInterval(timer);
  }, [loadStatus, busy]);

  const radars = useMemo(() => flattenRadars(status?.radars || []), [status]);
  const selected: GoFinRadar | undefined = radars.find((r) => r.id === radarId) || radars[0];

  // A new export means new pages: reload the frame by changing its URL.
  const frameSrc = selected?.path
    ? `${GOFIN_SITE_BASE}${selected.path}?v=${encodeURIComponent(status?.generatedAt || '')}`
    : undefined;

  const openInStockPulse = useCallback((symbol: string) => navigate(`/analysis/${symbol}`), [navigate]);

  const handleFrameLoad = () => {
    observerRef.current?.disconnect();
    const doc = iframeRef.current?.contentDocument;
    if (!doc?.body) return;
    attachTickerLinks(doc, openInStockPulse);
    // Some radars (e.g. Market Metrics) render their rows with JavaScript after load.
    let pending = false;
    const observer = new MutationObserver(() => {
      if (pending) return;
      pending = true;
      window.requestAnimationFrame(() => {
        pending = false;
        attachTickerLinks(doc, openInStockPulse);
      });
    });
    observer.observe(doc.body, { childList: true, subtree: true });
    observerRef.current = observer;
  };

  useEffect(() => () => observerRef.current?.disconnect(), []);

  const handleRefresh = async () => {
    setRequesting(true);
    setRefreshMessage(null);
    try {
      setRefreshMessage(await requestGoFinRefresh());
      await loadStatus();
    } catch (err) {
      setRefreshMessage(err instanceof Error ? err.message : 'Could not start a GoFin run');
    } finally {
      setRequesting(false);
    }
  };

  const pill = pillFor(status);
  const runner = status?.runner;

  return (
    <div className="min-h-screen" style={{ background: 'var(--bg-primary)' }}>
      <div className="container mx-auto px-4 pt-6 pb-4">
        {/* Header */}
        <div
          className="mb-4 backdrop-blur-sm border rounded-2xl p-5"
          style={{ background: 'var(--header-bg)', borderColor: 'var(--header-border)', boxShadow: 'var(--shadow-glass-small)' }}
        >
          <div className="flex flex-wrap items-start justify-between gap-4">
            <div>
              <h1 className="text-2xl md:text-3xl font-bold flex items-center gap-2" style={{ color: 'var(--text-primary)' }}>
                <RadarIcon className="w-7 h-7 text-indigo-400" />
                Market Radars
              </h1>
              <p className="text-sm mt-1" style={{ color: 'var(--text-secondary)' }}>
                End-of-day scans from GoFin across {status?.symbolCount || 'the'} S&amp;P 500, mega-cap and watchlist names
                {status?.dataAsOf && <> · data through the <strong className="text-slate-200">{status.dataAsOf}</strong> close</>}
              </p>
            </div>
            <div className="flex items-center gap-3 flex-wrap">
              {pill && (
                <span className={`inline-flex items-center gap-1.5 text-xs px-2.5 py-1 rounded-full border ${PILL_STYLE[pill.tone]}`}>
                  <PillIcon tone={pill.tone} />
                  {pill.label}
                </span>
              )}
              <button
                type="button"
                onClick={handleRefresh}
                disabled={requesting || busy || !status?.runnerOnline}
                className="inline-flex items-center gap-2 px-4 py-2 rounded-xl text-sm font-medium bg-indigo-500/20 border border-indigo-500/30 text-indigo-200 hover:bg-indigo-500/30 disabled:opacity-50 disabled:cursor-not-allowed transition-colors"
                title={status?.runnerOnline ? 'Pull fresh market data and rebuild the radars' : 'The GoFin runner is not running'}
              >
                <RefreshCw className={`w-4 h-4 ${busy ? 'animate-spin' : ''}`} />
                {busy ? 'Updating' : 'Update now'}
              </button>
            </div>
          </div>

          {/* Run details */}
          {runner && (
            <div className="mt-3 text-xs flex flex-wrap gap-x-4 gap-y-1" style={{ color: 'var(--text-tertiary)' }}>
              {runner.state === 'running' && runner.message && <span>{runner.message}…</span>}
              {runner.state !== 'running' && runner.finishedAt && (
                <span>
                  Last run {formatTime(runner.finishedAt)}
                  {runner.message ? ` · ${runner.message}` : ''}
                </span>
              )}
              {status?.runnerOnline && runner.nextScheduledRun && (
                <span className="inline-flex items-center gap-1">
                  <Clock className="w-3 h-3" /> Next scheduled {formatTime(runner.nextScheduledRun)}
                </span>
              )}
              {runner.state === 'failed' && runner.logTail && runner.logTail.length > 0 && (
                <button type="button" className="inline-flex items-center gap-1 text-amber-300" onClick={() => setShowLog((v) => !v)}>
                  Run log <ChevronDown className={`w-3 h-3 transition-transform ${showLog ? 'rotate-180' : ''}`} />
                </button>
              )}
            </div>
          )}
          {showLog && runner?.logTail && (
            <pre className="mt-2 max-h-56 overflow-auto text-xs p-3 rounded-lg bg-slate-950/70 text-slate-300 whitespace-pre-wrap">
              {runner.logTail.join('\n')}
            </pre>
          )}
          {refreshMessage && <p className="mt-2 text-sm text-indigo-200">{refreshMessage}</p>}
          {loadError && <p className="mt-2 text-sm text-red-300">Could not load GoFin status: {loadError}</p>}

          {/* Radar tabs */}
          {radars.length > 0 && (
            <div className="mt-4 flex gap-2 overflow-x-auto pb-1" role="tablist">
              {radars.map((radar) => {
                const active = radar.id === selected?.id;
                return (
                  <button
                    key={radar.id}
                    type="button"
                    role="tab"
                    aria-selected={active}
                    onClick={() => navigate(`/radars/${radar.id}`)}
                    className={`whitespace-nowrap px-3 py-1.5 rounded-lg text-sm transition-colors ${
                      active
                        ? 'bg-indigo-500/25 border border-indigo-500/40 text-indigo-200'
                        : 'bg-slate-800/50 border border-transparent text-slate-300 hover:bg-slate-700/50'
                    }`}
                  >
                    {radar.title}
                  </button>
                );
              })}
            </div>
          )}
        </div>

        {/* Embedded radar, or how to get one */}
        {status && !status.available ? (
          <div className="glass rounded-2xl p-8 text-center" style={{ color: 'var(--text-secondary)' }}>
            <RadarIcon className="w-12 h-12 mx-auto mb-3 text-indigo-400" />
            <h2 className="text-lg font-semibold mb-2" style={{ color: 'var(--text-primary)' }}>
              {busy ? 'Building the radars for the first time…' : 'No radar pages yet'}
            </h2>
            <p className="text-sm max-w-xl mx-auto">
              {status.runnerOnline
                ? busy
                  ? 'The first run downloads a year of prices for about 600 symbols and takes a few minutes.'
                  : 'Press “Update now” to run GoFin.'
                : 'Start the GoFin runner with "docker compose up -d gofin". It needs your GoFin checkout at ../GoFin (or GOFIN_DIR in .env).'}
            </p>
          </div>
        ) : (
          frameSrc && (
            <iframe
              key={selected?.id}
              ref={iframeRef}
              title={selected?.title || 'GoFin radar'}
              src={frameSrc}
              onLoad={handleFrameLoad}
              className="w-full rounded-2xl border"
              style={{ height: 'calc(100vh - 230px)', minHeight: 520, borderColor: 'var(--glass-border)', background: '#0b1220' }}
            />
          )
        )}
        {!status && !loadError && (
          <div className="flex justify-center py-16 text-slate-400">
            <Loader2 className="w-6 h-6 animate-spin" />
          </div>
        )}
      </div>
    </div>
  );
};

export default Radars;
