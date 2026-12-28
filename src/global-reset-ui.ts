import {compactLocalDateTime,EMPIRICAL_FIVE_HOUR_WEEKLY_COST,HOUR,DAY} from "./credit-ui.ts";
export type GlobalResetSummary={
 last_reset_at:string|null;avg_days:number|null;median_days:number|null;
 median_estimate_at?:string|null;p24?:number|null;p48?:number|null;age_days?:number|null;
 forecast_checked_at?:string|null;announced_deadline_at?:string|null;announcement_post_at?:string|null;timeline_checked_at?:string|null;verified_reset_times?:string[]|null
};
/** A dated, still-active official commitment. An overdue deadline is not proof of a reset. */
export function pendingAnnouncement(global:GlobalResetSummary|null|undefined,now=Date.now()):number|null{
 const target=Date.parse(global?.announced_deadline_at??""),post=Date.parse(global?.announcement_post_at??""),last=Date.parse(global?.last_reset_at??"");
 return Number.isFinite(target)&&Number.isFinite(post)&&Number.isFinite(last)&&post<=now&&post>last&&target>post?target:null;
}
export function announcedDeadline(global:GlobalResetSummary|null|undefined,now=Date.now()):number|null{
 const target=pendingAnnouncement(global,now);return target!==null&&target>now?target:null;
}

/** Compact countdown; round up so a pending deadline never says zero. */
export function resetCountdown(ms:number):string{
 const minutes=Math.max(0,Math.ceil(ms/60000));
 const days=Math.floor(minutes/1440),hours=Math.floor(minutes%1440/60),mins=minutes%60;
 return (days?days+"天":"")+(hours?hours+"h":"")+(mins||(!days&&!hours)?mins+"m":"");
}

/** Global Reset takes precedence only inside the current weekly window.
 * The projection is a planning estimate, not an official quota conversion.
 * Use actual remaining quota at the current time, not the old week's slope.
 * If the deadline is too close, the best sustainable average leaves quota. */
export function globalQuotaPlan(global:GlobalResetSummary|null|undefined,weeklyReset:string|null|undefined,
 used:number|null|undefined,now=Date.now(),five?:{used:number|null;reset:string|null;confirmed:boolean}){
 const end=announcedDeadline(global,now),weeklyEnd=Date.parse(weeklyReset??"");
 if(end===null||!Number.isFinite(weeklyEnd)||end>=weeklyEnd||now<weeklyEnd-7*DAY||
    typeof used!=="number"||!Number.isFinite(used)||used<0||used>100)return null;
 const remaining=100-used;
 const maxRate=EMPIRICAL_FIVE_HOUR_WEEKLY_COST/(5*HOUR);
 const fiveEnd=Date.parse(five?.reset??"");
 const limited=!!five?.confirmed&&Number.isFinite(fiveEnd)&&fiveEnd>now&&fiveEnd<=now+5*HOUR+120000
  &&typeof five.used==="number"&&five.used>=0&&five.used<=100;
 const first=limited?Math.min(end,fiveEnd)-now:0;
 const cap=limited?EMPIRICAL_FIVE_HOUR_WEEKLY_COST*(1-five!.used!/100):Infinity;
 const after=end-now-first;
 const spend=(rate:number)=>Math.min(cap,rate*first)+rate*after;
 // Choose the gentlest constant slope that uses the remaining budget, up
 // to the empirical maximum. A depleted current 5h window must wait.
 let rate=maxRate;
 if(spend(maxRate)>=remaining){
  let lo=0,hi=maxRate;
  for(let i=0;i<48;i++){const mid=(lo+hi)/2;if(spend(mid)<remaining)lo=mid;else hi=mid;}
  rate=hi;
 }
 const ideal:number[][]=[[now,remaining]];
 const firstSpend=Math.min(cap,rate*first);
 const firstEnd=now+first;
 if(first>0){
  if(rate>0&&firstSpend<rate*first)ideal.push([now+firstSpend/rate,Math.max(0,remaining-firstSpend)]);
  ideal.push([firstEnd,Math.max(0,remaining-firstSpend)]);
 }
 const target=Math.max(0,remaining-spend(rate));
 ideal.push([end,target]);
 return {end,remaining,target,ideal:ideal.filter((point,i)=>i===0||point[0]>ideal[i-1][0])};
}

export function globalResetCard(global:GlobalResetSummary|null,now=Date.now()){
 const last=Date.parse(global?.last_reset_at??""),deadline=pendingAnnouncement(global,now),overdue=deadline!==null&&deadline<=now;
 return {last:Number.isFinite(last)&&last<=now?"上次 "+compactLocalDateTime(global?.last_reset_at)+" · 已 "+resetCountdown(now-last):"尚無有效重置紀錄",
  announcement:deadline===null?"": "公告最遲 "+compactLocalDateTime(new Date(deadline).toISOString()),
  countdown:deadline===null?"":overdue?"逾時 "+resetCountdown(now-deadline)+" · 待確認":"剩 "+resetCountdown(deadline-now),overdue};
}

export function globalResetSummary(global:GlobalResetSummary|null,now=Date.now()):string{
 if(!global?.last_reset_at)return "尚無資料 · codex-reset.com";
 const last=Date.parse(global.last_reset_at);
 if(!Number.isFinite(last)||last>now)return "Global Reset 記錄時間異常，等待重新更新";
 const elapsed=Math.floor((now-last)/60000);
 const age=`${Math.floor(elapsed/60)} 小時 ${elapsed%60} 分`;
 const card=globalResetCard(global,now);
 const stats=card.announcement?"\n"+card.announcement+" · "+card.countdown:"";
 return "上次 "+compactLocalDateTime(global.last_reset_at)+" · 已 "+age+stats;
}


export type CalendarReset={at:number;kind:"observed"|"announced"|"overdue"};
export function calendarResets(global:GlobalResetSummary|null|undefined,now=Date.now()):CalendarReset[]{
 const source=[...(global?.verified_reset_times??[]),global?.last_reset_at??""];
 const times=[...new Set(source.map(value=>Date.parse(value)).filter(t=>Number.isFinite(t)&&t<=now))].sort((a,b)=>a-b);
 const deadline=pendingAnnouncement(global,now);
 return [...times.map(at=>({at,kind:"observed" as const})),...(deadline===null?[]:[{at:deadline,kind:deadline>now?"announced" as const:"overdue" as const}])];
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
