// GoFin market radars, served by the backend's /gofin endpoints.

const GOFIN_BASE = '/api/v1/gofin';

/** Where the backend serves GoFin's static radar pages. */
export const GOFIN_SITE_BASE = `${GOFIN_BASE}/site/`;

export interface GoFinRadar {
  id: string;
  title: string;
  /** Path below GOFIN_SITE_BASE; absent on groups. */
  path?: string;
  items?: GoFinRadar[];
}

export type GoFinRunState = 'idle' | 'running' | 'succeeded' | 'failed';

export interface GoFinRunner {
  state?: GoFinRunState;
  trigger?: 'startup' | 'schedule' | 'manual';
  startedAt?: string | null;
  finishedAt?: string | null;
  lastSuccessAt?: string | null;
  nextScheduledRun?: string;
  message?: string;
  days?: number;
  exitCode?: number | null;
  logTail?: string[];
  heartbeatAt?: string;
}

export interface GoFinStatus {
  available: boolean;
  runnerOnline: boolean;
  runRequested: boolean;
  runner: GoFinRunner | null;
  dataAsOf: string | null;
  generatedAt: string | null;
  symbolCount: number;
  radars: GoFinRadar[];
}

export interface GoFinMetrics {
  date: string;
  close: number | null;
  prevClose: number | null;
  changePct: number | null;
  sma50: number | null;
  sma200: number | null;
  aboveSma50: boolean | null;
  aboveSma200: boolean | null;
  rsi: number | null;
  atr: number | null;
  atrPct: number | null;
  volume: number | null;
  avgVolume20: number | null;
  relativeVolume: number | null;
  high52w: number | null;
  below52wHighPct: number | null;
}

export interface GoFinSmaOutcome {
  date?: string;
  status: 'selected' | 'no_trigger' | 'filtered' | string;
  reason?: string;
  signal?: string;
  direction?: 'bullish' | 'bearish' | string;
  score?: number;
  reasons?: string[];
  cross?: string;
  candle_pattern?: string;
  distance_pct?: number;
}

export interface GoFinSipOutcome {
  date: string;
  rank: number | null;
  rankOf: number;
  blendedScore: number | null;
  roi30d: number | null;
  roi90d: number | null;
  winRate30d: number | null;
  winRate90d: number | null;
  maxDrawdown90d: number | null;
}

export interface GoFinMemeOutcome {
  date: string;
  rank: number;
  rankOf: number;
  isNew: boolean;
  alert: boolean;
  sourceCount: number;
}

export interface GoFinSignals {
  symbol: string;
  security: string | null;
  dataAsOf: string | null;
  metrics: GoFinMetrics | null;
  history: { date: string; close: number | null; rsi: number | null }[];
  radars: {
    sma?: GoFinSmaOutcome;
    sip?: GoFinSipOutcome;
    meme?: GoFinMemeOutcome;
  };
}

export interface GoFinHighlightRow {
  symbol: string;
  security: string | null;
  close: number | null;
  changePct: number | null;
  rsi: number | null;
  smaSignal?: string;
  smaDirection?: string;
  smaScore?: number;
  sipRank?: number;
  memeRank?: number;
}

export interface GoFinHighlights {
  dataAsOf: string | null;
  smaSignals: GoFinHighlightRow[];
  sipLeaders: GoFinHighlightRow[];
  memeLeaders: GoFinHighlightRow[];
  overbought: GoFinHighlightRow[];
  oversold: GoFinHighlightRow[];
}

export const fetchGoFinStatus = async (): Promise<GoFinStatus> => {
  const response = await fetch(`${GOFIN_BASE}/status`);
  if (!response.ok) throw new Error(`HTTP error! status: ${response.status}`);
  return response.json();
};

/** Resolves to the server's message; rejects with it when the run can't be requested. */
export const requestGoFinRefresh = async (): Promise<string> => {
  const response = await fetch(`${GOFIN_BASE}/refresh`, { method: 'POST' });
  const body = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(body.message || `HTTP error! status: ${response.status}`);
  return body.message || 'GoFin run requested';
};

/** GoFin data for one ticker, or null when GoFin doesn't cover it. */
export const fetchGoFinSignals = async (ticker: string): Promise<GoFinSignals | null> => {
  const response = await fetch(`${GOFIN_BASE}/signals/${encodeURIComponent(ticker.toUpperCase())}`);
  if (response.status === 404) return null;
  if (!response.ok) throw new Error(`HTTP error! status: ${response.status}`);
  return response.json();
};

export const fetchGoFinHighlights = async (limit = 8): Promise<GoFinHighlights> => {
  const response = await fetch(`${GOFIN_BASE}/highlights?limit=${limit}`);
  if (!response.ok) throw new Error(`HTTP error! status: ${response.status}`);
  return response.json();
};

/** "BOUNCE_UP" -> "Bounce up" */
export const humanizeSignal = (signal?: string): string => {
  if (!signal) return '';
  const words = signal.toLowerCase().split('_').join(' ');
  return words.charAt(0).toUpperCase() + words.slice(1);
};

/** Flattens nav groups into leaf radars (which have a path). */
export const flattenRadars = (radars: GoFinRadar[]): GoFinRadar[] =>
  radars.flatMap((r) => (r.items ? flattenRadars(r.items) : r.path ? [r] : []));
