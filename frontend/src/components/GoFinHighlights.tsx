import React, { useEffect, useState } from 'react';
import { Link } from 'react-router-dom';
import { Flame, Radar, Repeat, TrendingDown, TrendingUp } from 'lucide-react';
import GlassContainer from './GlassContainer';
import { fetchGoFinHighlights, GoFinHighlightRow, GoFinHighlights as Highlights, humanizeSignal } from '../services/gofin';

const change = (value: number | null) =>
  value === null ? null : (
    <span className={value >= 0 ? 'text-emerald-400' : 'text-red-400'}>
      {value >= 0 ? '+' : ''}
      {value.toFixed(2)}%
    </span>
  );

interface ColumnProps {
  title: string;
  icon: React.ReactNode;
  rows: GoFinHighlightRow[];
  radarId: string;
  detail: (row: GoFinHighlightRow) => React.ReactNode;
  empty: string;
}

const Column = ({ title, icon, rows, radarId, detail, empty }: ColumnProps) => (
  <div className="min-w-0">
    <Link
      to={`/radars/${radarId}`}
      className="flex items-center gap-2 text-sm font-semibold text-slate-200 hover:text-indigo-300 mb-2"
    >
      {icon}
      {title}
    </Link>
    {rows.length === 0 ? (
      <p className="text-xs text-slate-500">{empty}</p>
    ) : (
      <ul className="space-y-1">
        {rows.map((row) => (
          <li key={row.symbol}>
            <Link
              to={`/analysis/${row.symbol}`}
              className="flex items-center justify-between gap-2 px-2 py-1.5 rounded-lg hover:bg-slate-700/40 text-sm"
              title={row.security || row.symbol}
            >
              <span className="font-semibold text-slate-100 w-14 shrink-0">{row.symbol}</span>
              <span className="text-xs text-slate-400 truncate flex-1">{detail(row)}</span>
              <span className="text-xs shrink-0">{change(row.changePct)}</span>
            </Link>
          </li>
        ))}
      </ul>
    )}
  </div>
);

/** Today's standout names from the GoFin radars. Renders nothing until GoFin has data. */
const GoFinHighlights = () => {
  const [data, setData] = useState<Highlights | null>(null);

  useEffect(() => {
    fetchGoFinHighlights(6)
      .then(setData)
      .catch(() => setData(null));
  }, []);

  if (!data?.dataAsOf) return null;

  const bullish = data.smaSignals.filter((r) => r.smaDirection !== 'bearish');
  const bearish = data.smaSignals.filter((r) => r.smaDirection === 'bearish');

  return (
    <GlassContainer className="p-6">
      <div className="flex items-center justify-between flex-wrap gap-2 mb-4">
        <h2 className="text-xl font-semibold text-white flex items-center gap-2">
          <Radar className="w-5 h-5 text-indigo-400" />
          Today's Radar Picks
          <span className="text-xs font-normal text-slate-400">GoFin · close of {data.dataAsOf}</span>
        </h2>
        <Link to="/radars" className="text-sm text-indigo-400 hover:text-indigo-300">
          Open radars →
        </Link>
      </div>
      <div className="grid grid-cols-1 md:grid-cols-2 xl:grid-cols-4 gap-6">
        <Column
          title="SMA setups"
          icon={<TrendingUp className="w-4 h-4 text-emerald-400" />}
          rows={(bullish.length ? bullish : bearish).slice(0, 6)}
          radarId="sma_radar"
          detail={(r) => `${humanizeSignal(r.smaSignal)} · ${r.smaScore?.toFixed(0)}`}
          empty="No SMA signals today."
        />
        <Column
          title="Steady accumulators (SIP)"
          icon={<Repeat className="w-4 h-4 text-cyan-400" />}
          rows={data.sipLeaders}
          radarId="sip_radar"
          detail={(r) => `#${r.sipRank}`}
          empty="SIP ranks unavailable."
        />
        <Column
          title="Meme momentum"
          icon={<Flame className="w-4 h-4 text-amber-400" />}
          rows={data.memeLeaders}
          radarId="meme_radar"
          detail={(r) => `#${r.memeRank}`}
          empty="No meme data."
        />
        <Column
          title="RSI extremes"
          icon={<TrendingDown className="w-4 h-4 text-red-400" />}
          rows={[...data.overbought.slice(0, 3), ...data.oversold.slice(0, 3)]}
          radarId="rsi_radar"
          detail={(r) => `RSI ${r.rsi?.toFixed(0)} · ${r.rsi !== null && r.rsi >= 70 ? 'overbought' : 'oversold'}`}
          empty="Nothing above 70 or below 30."
        />
      </div>
    </GlassContainer>
  );
};

export default GoFinHighlights;
