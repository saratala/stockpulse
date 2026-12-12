import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Radar, ExternalLink } from 'lucide-react';
import GlassContainer from './GlassContainer';
import { fetchGoFinSignals, GoFinSignals, humanizeSignal } from '../services/gofin';

const fmt = (value: number | null | undefined, digits = 2, suffix = '') =>
  value === null || value === undefined ? '—' : `${value.toFixed(digits)}${suffix}`;

const signed = (value: number | null | undefined, suffix = '%') =>
  value === null || value === undefined ? '—' : `${value > 0 ? '+' : ''}${value.toFixed(2)}${suffix}`;

const Stat = ({ label, value, tone }: { label: string; value: string; tone?: 'up' | 'down' | 'warn' }) => {
  const color =
    tone === 'up' ? 'text-emerald-400' : tone === 'down' ? 'text-red-400' : tone === 'warn' ? 'text-amber-400' : 'text-slate-100';
  return (
    <div className="p-3 rounded-xl bg-slate-800/50">
      <div className="text-xs text-slate-400">{label}</div>
      <div className={`text-base font-medium ${color}`}>{value}</div>
    </div>
  );
};

const rsiTone = (rsi: number | null | undefined) =>
  rsi === null || rsi === undefined ? undefined : rsi >= 70 ? 'down' : rsi <= 30 ? 'up' : undefined;

/** RSI closes for the last few sessions as a tiny inline line. */
const Sparkline = ({ values }: { values: number[] }) => {
  if (values.length < 2) return null;
  const min = Math.min(...values);
  const max = Math.max(...values);
  const span = max - min || 1;
  const points = values
    .map((v, i) => `${(i / (values.length - 1)) * 100},${28 - ((v - min) / span) * 24}`)
    .join(' ');
  const rising = values[values.length - 1] >= values[0];
  return (
    <svg viewBox="0 0 100 30" preserveAspectRatio="none" className="w-24 h-6" aria-hidden="true">
      <polyline points={points} fill="none" strokeWidth="2" stroke={rising ? '#34d399' : '#f87171'} />
    </svg>
  );
};

/** GoFin's end-of-day view of one ticker: shared metrics plus each radar's verdict. */
const GoFinSignalsCard = ({ ticker }: { ticker: string }) => {
  const [data, setData] = useState<GoFinSignals | null>(null);
  const [state, setState] = useState<'loading' | 'ready' | 'missing' | 'error'>('loading');

  useEffect(() => {
    let cancelled = false;
    setState('loading');
    fetchGoFinSignals(ticker)
      .then((result) => {
        if (cancelled) return;
        setData(result);
        setState(result ? 'ready' : 'missing');
      })
      .catch(() => !cancelled && setState('error'));
    return () => {
      cancelled = true;
    };
  }, [ticker]);

  if (state === 'loading') return null;

  const header = (
    <div className="flex items-center justify-between mb-4 gap-2 flex-wrap">
      <h3 className="text-lg font-bold text-slate-50 flex items-center gap-2">
        <Radar className="w-5 h-5 text-indigo-400" />
        GoFin Radars
        {data?.dataAsOf && <span className="text-xs font-normal text-slate-400">close of {data.dataAsOf}</span>}
      </h3>
      <Link to="/radars" className="text-sm text-indigo-400 hover:text-indigo-300 flex items-center gap-1">
        All radars <ExternalLink className="w-3.5 h-3.5" />
      </Link>
    </div>
  );

  if (state !== 'ready' || !data) {
    return (
      <GlassContainer>
        <div className="p-6">
          {header}
          <p className="text-sm text-slate-400">
            {state === 'missing'
              ? `${ticker.toUpperCase()} isn't in GoFin's universe (S&P 500, largest US companies and the watchlist).`
              : 'GoFin data is unavailable right now.'}
          </p>
        </div>
      </GlassContainer>
    );
  }

  const m = data.metrics;
  const { sma, sip, meme } = data.radars;
  const rsiHistory = data.history.map((h) => h.rsi).filter((v): v is number => v !== null);

  return (
    <GlassContainer>
      <div className="p-6">
        {header}

        {/* Radar verdicts */}
        <div className="grid grid-cols-1 md:grid-cols-3 gap-3 mb-4">
          <div className="p-3 rounded-xl bg-slate-800/50">
            <div className="text-xs text-slate-400 mb-1">SMA Radar</div>
            {sma?.status === 'selected' ? (
              <>
                <div className={`font-semibold ${sma.direction === 'bearish' ? 'text-red-400' : 'text-emerald-400'}`}>
                  {humanizeSignal(sma.signal)}
                </div>
                <div className="text-xs text-slate-400">
                  {sma.direction} · score {fmt(sma.score, 1)}
                  {sma.distance_pct !== undefined && ` · ${signed(sma.distance_pct)} from SMA`}
                </div>
              </>
            ) : (
              <div className="text-slate-300 text-sm">
                No signal{sma?.distance_pct !== undefined && <span className="text-slate-400"> · {signed(sma.distance_pct)} from SMA</span>}
              </div>
            )}
          </div>

          <div className="p-3 rounded-xl bg-slate-800/50">
            <div className="text-xs text-slate-400 mb-1">SIP Radar (steady accumulation)</div>
            {sip?.rank ? (
              <>
                <div className="font-semibold text-slate-100">
                  #{sip.rank} <span className="text-xs font-normal text-slate-400">of {sip.rankOf}</span>
                </div>
                <div className="text-xs text-slate-400">
                  90d ROI {signed(sip.roi90d)} · win rate {fmt(sip.winRate90d, 0, '%')}
                </div>
              </>
            ) : (
              <div className="text-slate-300 text-sm">Not ranked</div>
            )}
          </div>

          <div className="p-3 rounded-xl bg-slate-800/50">
            <div className="text-xs text-slate-400 mb-1">Meme Radar</div>
            {meme ? (
              <>
                <div className="font-semibold text-amber-400">
                  #{meme.rank} <span className="text-xs font-normal text-slate-400">of {meme.rankOf}</span>
                </div>
                <div className="text-xs text-slate-400">
                  {[meme.isNew && 'new this week', meme.alert && 'alert'].filter(Boolean).join(' · ') || 'in meme ETF holdings'}
                </div>
              </>
            ) : (
              <div className="text-slate-300 text-sm">Not on the list</div>
            )}
          </div>
        </div>

        {/* Shared daily metrics */}
        {m && (
          <div className="grid grid-cols-2 md:grid-cols-4 gap-3">
            <Stat label="Close" value={`$${fmt(m.close)}`} />
            <Stat
              label="Day change"
              value={signed(m.changePct)}
              tone={m.changePct === null ? undefined : m.changePct >= 0 ? 'up' : 'down'}
            />
            <div className="p-3 rounded-xl bg-slate-800/50 flex items-center justify-between">
              <div>
                <div className="text-xs text-slate-400">RSI 14</div>
                <div
                  className={`text-base font-medium ${
                    rsiTone(m.rsi) === 'down' ? 'text-red-400' : rsiTone(m.rsi) === 'up' ? 'text-emerald-400' : 'text-slate-100'
                  }`}
                >
                  {fmt(m.rsi, 1)}
                </div>
              </div>
              <Sparkline values={rsiHistory} />
            </div>
            <Stat label="ATR 14" value={`$${fmt(m.atr)} (${fmt(m.atrPct, 1, '%')})`} />
            <Stat
              label="vs SMA 50"
              value={m.aboveSma50 === null ? '—' : `${m.aboveSma50 ? 'Above' : 'Below'} · $${fmt(m.sma50)}`}
              tone={m.aboveSma50 === null ? undefined : m.aboveSma50 ? 'up' : 'down'}
            />
            <Stat
              label="vs SMA 200"
              value={m.aboveSma200 === null ? '—' : `${m.aboveSma200 ? 'Above' : 'Below'} · $${fmt(m.sma200)}`}
              tone={m.aboveSma200 === null ? undefined : m.aboveSma200 ? 'up' : 'down'}
            />
            <Stat label="Below 52w high" value={fmt(m.below52wHighPct, 1, '%')} />
            <Stat
              label="Relative volume"
              value={m.relativeVolume === null ? '—' : `${m.relativeVolume.toFixed(2)}×`}
              tone={m.relativeVolume !== null && m.relativeVolume >= 1.5 ? 'warn' : undefined}
            />
          </div>
        )}
      </div>
    </GlassContainer>
  );
};

export default GoFinSignalsCard;
