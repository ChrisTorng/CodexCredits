import {compactLocalDateTime} from "./credit-ui.ts";
export type GlobalResetSummary={
 last_reset_at:string|null;avg_days:number|null;median_days:number|null;
 median_estimate_at?:string|null;p24?:number|null;p48?:number|null;age_days?:number|null;
 forecast_checked_at?:string|null;announced_deadline_at?:string|null;announcement_post_at?:string|null;timeline_checked_at?:string|null;verified_reset_times?:string[]|null
};
/** Only a future, dated announcement. The historical-statistics forecast is never a deadline. */
export function announcedDeadline(global:GlobalResetSummary|null|undefined,now=Date.now()):number|null{
 const target=Date.parse(global?.announced_deadline_at??""),post=Date.parse(global?.announcement_post_at??""),last=Date.parse(global?.last_reset_at??"");
 return Number.isFinite(target)&&Number.isFinite(post)&&Number.isFinite(last)&&target>now&&post<=now&&post>last&&target>post?target:null;
}

export function globalResetSummary(global:GlobalResetSummary|null,now=Date.now()):string{
 if(!global?.last_reset_at)return "尚無資料 · codex-reset.com";
 const last=Date.parse(global.last_reset_at);
 if(!Number.isFinite(last)||last>now)return "Global Reset 記錄時間異常，等待重新更新";
 const elapsed=Math.floor((now-last)/60000);
 const age=`${Math.floor(elapsed/60)} 小時 ${elapsed%60} 分`;
 const deadline=announcedDeadline(global,now);
 const stats=deadline!==null?"\n公告最遲 "+compactLocalDateTime(new Date(deadline).toISOString()):"";
 return "上次 "+compactLocalDateTime(global.last_reset_at)+" · 已 "+age+stats;
}


export type CalendarReset={at:number;kind:"observed"|"announced"};
export function calendarResets(global:GlobalResetSummary|null|undefined,now=Date.now()):CalendarReset[]{
 const source=[...(global?.verified_reset_times??[]),global?.last_reset_at??""];
 const times=[...new Set(source.map(value=>Date.parse(value)).filter(t=>Number.isFinite(t)&&t<=now))].sort((a,b)=>a-b);
 const deadline=announcedDeadline(global,now);
 return [...times.map(at=>({at,kind:"observed" as const})),...(deadline===null?[]:[{at:deadline,kind:"announced" as const}])];
}
export function calendarMonth(year:number,month:number,global:GlobalResetSummary|null|undefined,now=Date.now()){
 const first=new Date(year,month,1),count=new Date(first.getFullYear(),first.getMonth()+1,0).getDate();
 const resets=calendarResets(global,now);
 const days=Array.from({length:count},(_,i)=>{
  const date=new Date(first.getFullYear(),first.getMonth(),i+1),next=new Date(first.getFullYear(),first.getMonth(),i+2);
  return {day:i+1,at:date.getTime(),resets:resets.filter(r=>r.at>=date.getTime()&&r.at<next.getTime())};
 });
 return {year:first.getFullYear(),month:first.getMonth(),offset:first.getDay(),days};
}

/** Five local calendar weeks, ending in the current or announced deadline week. */
export function calendarRecentWeeks(global:GlobalResetSummary|null|undefined,now=Date.now()){
 const resets=calendarResets(global,now);
 const anchor=new Date(Math.max(now,announcedDeadline(global,now)??now));
 anchor.setHours(0,0,0,0);
 anchor.setDate(anchor.getDate()-anchor.getDay()-28);
 return Array.from({length:35},(_,i)=>{
  const date=new Date(anchor);date.setDate(date.getDate()+i);
  const next=new Date(date);next.setDate(next.getDate()+1);
  return {day:date.getDate(),at:date.getTime(),resets:resets.filter(r=>r.at>=date.getTime()&&r.at<next.getTime())};
 });
}
