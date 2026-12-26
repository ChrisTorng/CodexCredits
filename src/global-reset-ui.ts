import {compactLocalDateTime} from "./credit-ui.ts";
export type GlobalResetSummary={
 last_reset_at:string|null;avg_days:number|null;median_days:number|null;
 median_estimate_at?:string|null;p24?:number|null;p48?:number|null;age_days?:number|null
};
/** Historical facts only; no forecast is shown. */
export function globalResetSummary(global:GlobalResetSummary|null,now=Date.now()):string{
 if(!global?.last_reset_at)return "尚無資料 · codex-reset.com";
 const last=Date.parse(global.last_reset_at);
 if(!Number.isFinite(last)||last>now)return "Global Reset 記錄時間異常，等待重新更新";
 const age=(now-last)/86400000;
 const stats=global.median_days!=null&&Number.isFinite(global.median_days)?
  "\n近期間隔中位數 "+global.median_days.toFixed(1)+" 天":"";
 return "上次 "+compactLocalDateTime(global.last_reset_at)+" · 已 "+age.toFixed(1)+" 天"+(stats||"\n")+" · 來源 codex-reset.com";
}
