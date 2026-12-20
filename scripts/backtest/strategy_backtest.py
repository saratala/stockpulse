#!/usr/bin/env python3
"""Backtests behind docs/PAPER_TRADING.md (stdlib only; prices from Yahoo's daily chart API).

  python3 strategy_backtest.py fetch     CACHE_DIR TICKERS_FILE   # 3y adjusted daily bars (+SPY)
  python3 strategy_backtest.py rules     CACHE_DIR                # short-term entry/exit rules per trade
  python3 strategy_backtest.py portfolio CACHE_DIR                # monthly momentum / low-vol portfolios

TICKERS_FILE: one ticker per line, e.g.
  docker exec stockpulse_db psql -U postgres -d stockpulse -tA -c "select ticker from stocks" > tickers.txt
Indicator formulas match java-backend .../signals/Indicators.java and .../strategy/StrategyRules.java.
"""
import sys


def cmd_fetch():
    import json,urllib.request,os,time,sys
    C=sys.argv[2]; T=[t.strip() for t in open(sys.argv[3]) if t.strip()]+["SPY"]
    ok=0
    for t in T:
        f=f"{C}/{t}.json"
        if os.path.exists(f): ok+=1; continue
        try:
            r=urllib.request.Request(f"https://query1.finance.yahoo.com/v8/finance/chart/{t.replace('.','-')}?range=3y&interval=1d",headers={"User-Agent":"Mozilla/5.0"})
            d=json.load(urllib.request.urlopen(r,timeout=20))["chart"]["result"][0]
            q=d["indicators"]["quote"][0]; a=d["indicators"]["adjclose"][0]["adjclose"]
            rows=[]
            for i,ts in enumerate(d["timestamp"]):
                if None in (q["close"][i],q["open"][i],q["high"][i],q["low"][i],a[i]) or q["close"][i]==0: continue
                k=a[i]/q["close"][i]
                rows.append([ts,q["open"][i]*k,q["high"][i]*k,q["low"][i]*k,a[i],q["volume"][i] or 0])
            json.dump(rows,open(f,"w")); ok+=1
        except Exception as e: print(t,"ERR",str(e)[:60])
        time.sleep(0.25)
    print("ok",ok,"of",len(T))


def cmd_rules():
    import json,os,sys,math,random,statistics as st,datetime as dt
    C=sys.argv[2]; COST=0.0005
    data={}
    for f in os.listdir(C):
        rows=json.load(open(f"{C}/{f}"))
        if len(rows)>260: data[f[:-5]]=rows
    spy=data.pop("SPY"); dates=[r[0] for r in spy]; spyc={r[0]:r[4] for r in spy}
    def sma(a,i,n): return sum(a[i-n+1:i+1])/n
    def rsi(c,i,n):
        g=l=0
        for k in range(i-n+1,i+1):
            d=c[k]-c[k-1]; g+=max(d,0); l+=max(-d,0)
        return 100 if l==0 else 100-100/(1+g/l)
    def atr(o,h,l,c,i,n=14): return sum(max(h[k]-l[k],abs(h[k]-c[k-1]),abs(l[k]-c[k-1])) for k in range(i-n+1,i+1))/n
    spyclose=[r[4] for r in spy]; spyidx={d:i for i,d in enumerate(dates)}
    def regime(ts):
        i=spyidx.get(ts); return i is not None and i>=200 and spyclose[i]>sma(spyclose,i,200)
    trades={k:[] for k in ["A_app_up2pct","B_rsi2_meanrev","B2_rsi2+regime","C_breakout55","C2_breakout+regime","D_pullback_uptrend","R_random"]}
    random.seed(7)
    for t,rows in data.items():
        ts=[r[0] for r in rows];o=[r[1] for r in rows];h=[r[2] for r in rows];l=[r[3] for r in rows];c=[r[4] for r in rows];v=[r[5] for r in rows]
        n=len(c); busy={k:-1 for k in trades}
        def run(name,i,stop,tp,maxd,exit_fn):
            if i<=busy[name]: return
            e=c[i]; j=i
            while True:
                j+=1
                if j>=n: return
                if stop and l[j]<=stop: x=min(o[j],stop); break
                if tp and h[j]>=tp: x=max(o[j],tp); break
                if exit_fn and exit_fn(j): x=c[j]; break
                if j-i>=maxd: x=c[j]; break
            busy[name]=j
            trades[name].append((ts[i],ts[j],x/e-1-2*COST,j-i))
        for i in range(200,n-1):
            if c[i]<5: continue
            a=atr(o,h,l,c,i); s200=sma(c,i,200); s50=sma(c,i,50); s20=sma(c,i,20)
            chg=c[i]/c[i-1]-1
            if chg>0.02 and v[i]>1e6: run("A_app_up2pct",i,c[i]*0.985,c[i]*1.03,10,None)
            r2=rsi(c,i,2)
            if c[i]>s200 and r2<10:
                ex=lambda j:c[j]>sma(c,j,5)
                run("B_rsi2_meanrev",i,c[i]-3*a,None,10,ex)
                if regime(ts[i]): run("B2_rsi2+regime",i,c[i]-3*a,None,10,ex)
            if c[i]>=max(c[i-54:i+1]) and c[i]>s50>s200:
                ex=lambda j:c[j]<sma(c,j,20)
                run("C_breakout55",i,c[i]-2*a,None,40,ex)
                if regime(ts[i]): run("C2_breakout+regime",i,c[i]-2*a,None,40,ex)
            if s20>s50>s200 and rsi(c,i-1,14)<40<=rsi(c,i,14):
                run("D_pullback_uptrend",i,c[i]-2*a,c[i]+3*a,15,None)
            if random.random()<0.01: run("R_random",i,c[i]-2*a,c[i]+3*a,15,None)
    mid=dates[200+(len(dates)-200)//2]
    def spy_ret(t0,t1): return spyc[t1]/spyc[t0]-1 if t0 in spyc and t1 in spyc else 0
    print(f"test window {dt.date.fromtimestamp(dates[200])}..{dt.date.fromtimestamp(dates[-1])}; split {dt.date.fromtimestamp(mid)}; {len(data)} tickers; cost 5bp/side")
    print(f"{'rule':22}{'period':8}{'trades':>7}{'hit%':>6}{'avg%':>7}{'vsSPY%':>8}{'days':>6}{'avg/day bp':>11}")
    for k,v in trades.items():
        for per,sub in [("yr1",[x for x in v if x[0]<mid]),("yr2",[x for x in v if x[0]>=mid]),("all",v)]:
            if not sub: continue
            avg=st.mean(x[2] for x in sub); ex=st.mean(x[2]-spy_ret(x[0],x[1]) for x in sub); d=st.mean(x[3] for x in sub)
            print(f"{k:22}{per:8}{len(sub):7}{sum(x[2]>0 for x in sub)/len(sub)*100:6.0f}{avg*100:7.2f}{ex*100:8.2f}{d:6.1f}{ex/d*1e4:11.1f}")
    json.dump({k:v for k,v in trades.items()},open(os.path.join(os.path.dirname(C),"trades.json"),"w"))
    print("SPY total over window:",f"{(spyclose[-1]/spyclose[200]-1)*100:.1f}%")


def cmd_portfolio():
    import json,os,sys,statistics as st,datetime as dt,math
    C=sys.argv[2]; COST=0.0005
    data={f[:-5]:json.load(open(f"{C}/{f}")) for f in os.listdir(C)}
    spy=data.pop("SPY"); D=[r[0] for r in spy]; S=[r[4] for r in spy]
    px={t:{r[0]:r[4] for r in rows} for t,rows in data.items()}
    # month-end indices
    me=[i for i in range(1,len(D)) if dt.date.fromtimestamp(D[i]).month!=dt.date.fromtimestamp(D[i-1]).month]
    me=[i-1 for i in me]
    def p(t,i):
        return px[t].get(D[i])
    def vol(t,i,n=63):
        c=[px[t].get(D[k]) for k in range(i-n,i+1)]
        if None in c: return None
        r=[c[k]/c[k-1]-1 for k in range(1,len(c))]; return st.pstdev(r)
    strats={"EW_universe":[], "MOM_top20":[], "MOM_top20+regime":[], "LOWVOL_top40":[], "MOM+LOWVOL_top20":[], "SPY":[], "SPY+regime(200d)":[]}
    held={k:set() for k in strats}; eq={k:1.0 for k in strats}; curve={k:[] for k in strats}
    start=[m for m in me if m>=252][0]
    for a,b in zip([m for m in me if m>=start][:-1],[m for m in me if m>=start][1:]):
        ok=[t for t in px if p(t,a) and p(t,b) and p(t,a-252) and p(t,a-21)]
        mom={t:p(t,a-21)/p(t,a-252)-1 for t in ok}
        vo={t:vol(t,a) for t in ok}; vo={t:v for t,v in vo.items() if v}
        reg=S[a]>sum(S[a-199:a+1])/200
        rank_m=sorted(mom,key=mom.get,reverse=True)
        picks={"EW_universe":ok,"MOM_top20":rank_m[:20],"MOM_top20+regime":rank_m[:20] if reg else [],
               "LOWVOL_top40":sorted(vo,key=vo.get)[:40],
               "MOM+LOWVOL_top20":sorted([t for t in rank_m[:80] if t in vo],key=vo.get)[:20]}
        for k,pk in picks.items():
            r=st.mean(p(t,b)/p(t,a)-1 for t in pk) if pk else 0.0
            turn=len(set(pk)^held[k])/max(len(pk),1); held[k]=set(pk)
            eq[k]*=1+r-turn*COST; curve[k].append(eq[k])
        sr=S[b]/S[a]-1; eq["SPY"]*=1+sr; curve["SPY"].append(eq["SPY"])
        eq["SPY+regime(200d)"]*=1+(sr if reg else 0); curve["SPY+regime(200d)"].append(eq["SPY+regime(200d)"])
    months=len(curve["SPY"])
    print(f"{dt.date.fromtimestamp(D[start])} .. {dt.date.fromtimestamp(D[me[-1]])}: {months} monthly rebalances")
    def mdd(cv):
        pk=1;m=0
        for x in cv: pk=max(pk,x); m=min(m,x/pk-1)
        return m
    for k,cv in curve.items():
        rets=[cv[0]-1]+[cv[i]/cv[i-1]-1 for i in range(1,len(cv))]
        sh=st.mean(rets)/st.pstdev(rets)*math.sqrt(12) if st.pstdev(rets) else 0
        h1=cv[len(cv)//2-1]; 
        print(f"  {k:20} total {(cv[-1]-1)*100:+6.1f}% | 1st half {(h1-1)*100:+6.1f}% 2nd half {(cv[-1]/h1-1)*100:+6.1f}% | Sharpe {sh:4.2f} | max drawdown {mdd(cv)*100:5.1f}%")


if __name__ == "__main__":
    {"fetch": cmd_fetch, "rules": cmd_rules, "portfolio": cmd_portfolio}[sys.argv[1]]()
