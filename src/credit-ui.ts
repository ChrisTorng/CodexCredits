/** Shared Android/Windows Banked Reset countdown and local clock ticks. */
export type CreditExpiry={id:string;expires_at:string};
/** The usage API stores used_percent; UI values are the reverse (remaining). */
export type BankedQuota={five_hour:number|null;weekly:number|null;plan:string};
const quotaRemaining=(used:number|null|undefined):number|null=>
 typeof used==="number"&&Number.isFinite(used)&&used>=0&&used<=100?100-used:null;
/** OpenAI manual redemption requires an affected quota below 80% remaining.
 * On Pro only the weekly limit is covered; Plus/Business Standard cover both.
 */
export function bankedResetEligibility(usage:BankedQuota|null|undefined){
 const fiveRemaining=quotaRemaining(usage?.five_hour);
 const weeklyRemaining=quotaRemaining(usage?.weekly);
 const fiveCovered=!/^pro(?:$|[_ -]|[0-9])/i.test(usage?.plan??"");
 const known=weeklyRemaining!==null||(fiveCovered&&fiveRemaining!==null);
 const eligible=(fiveCovered&&fiveRemaining!==null&&fiveRemaining<80)
  ||(weeklyRemaining!==null&&weeklyRemaining<80);
 return {eligible,known,fiveCovered,fiveRemaining,weeklyRemaining};
}
/** Accenting a credit is a reminder, not a change to redemption eligibility. */
export function bankedResetNeedsAttention(usage:BankedQuota|null|undefined,available:number,fresh:boolean):boolean{
 if(!fresh||available<=0)return false;
 const quota=bankedResetEligibility(usage);
 return quota.weeklyRemaining===0||(quota.fiveCovered&&quota.fiveRemaining===0);
}
export function bankedQuotaLabel(value:number|null):string{
 return value===null?"尚無資料":Number(value.toFixed(1))+"%";
}

export const HOUR=3600000,DAY=24*HOUR;
export function activeCreditsByExpiry<T extends CreditExpiry>(items:readonly T[],now=Date.now()):T[]{
 return items.filter(c=>Number.isFinite(Date.parse(c.expires_at))&&Date.parse(c.expires_at)>now)
  .sort((a,b)=>Date.parse(a.expires_at)-Date.parse(b.expires_at)||(a.id<b.id?-1:a.id>b.id?1:0));
}
export function nearestCredit<T extends CreditExpiry>(items:readonly T[],now=Date.now()):T|undefined{
 return activeCreditsByExpiry(items,now)[0];
}
export function compactLocalDateTime(iso:string|null|undefined):string{
 if(!iso)return "—";
 const date=new Date(iso);
 if(!Number.isFinite(date.getTime()))return "—";
 const hh=String(date.getHours()).padStart(2,"0"),mm=String(date.getMinutes()).padStart(2,"0");
 return (date.getMonth()+1)+"/"+date.getDate()+" "+hh+":"+mm;
}
/** Prefer left of the pointer, flip to the right if necessary, and stay within chart. */
export function chartTooltipPosition(point:readonly number[],view:readonly number[],box:readonly number[]):[number,number]{
 const gap=18,pad=6,[width,height]=view,[tipWidth,tipHeight]=box;
 const left=point[0]-tipWidth-gap,right=point[0]+gap;
 const x=left>=pad?left:right+tipWidth+pad<=width?right:
  Math.max(pad,Math.min(Math.max(pad,width-tipWidth-pad),left));
 const y=Math.max(pad,Math.min(Math.max(pad,height-tipHeight-pad),point[1]-tipHeight/2));
 return [x,y];
}
/** Reserve the beginning/end labels before placing optional intermediate tick labels. */
export function quotaInteriorTicks(ticks:readonly number[],start:number,end:number,width:number,weekly:boolean):number[]{
 if(end<=start||width<160)return [];
 const edge=weekly?35:72,leftEdge=edge,rightEdge=width-edge,minGap=weekly?25:38;
 const kept:number[]=[];
 let lastX=-Infinity;
 for(const t of [...ticks].sort((a,b)=>a-b)){
  const x=5+(width-10)*(t-start)/(end-start);
  if(x<leftEdge||x>rightEdge||x-lastX<minGap)continue;
  kept.push(t);lastX=x;
 }
 return kept;
}
export function bankedCountdown(expiry:string,now=Date.now()):string{
 const ms=Date.parse(expiry)-now;
 if(!Number.isFinite(ms))return "到期時間不明";
 if(ms<=0)return "已到期";
 const d=Math.floor(ms/DAY),h=Math.floor(ms%DAY/HOUR),m=Math.floor(ms%HOUR/60000);
 return [d?d+"天":null,d||h?h+"小時":null,m+"分"].filter(Boolean).join(" ");
}
export function bankedWarningStage(expiry:string,now=Date.now()):string|null{
 const ms=Date.parse(expiry)-now;
 if(!Number.isFinite(ms)||ms<=0||ms>7*DAY)return null;
 if(ms<=5*HOUR)return "5h";
 if(ms<=DAY)return "1d";
 if(ms<=2*DAY)return "2d";
 if(ms<=3*DAY)return "3d";
 return "7d";
}
export function timelineTicks(start:number,end:number,weekly:boolean):number[]{
 if(!Number.isFinite(start)||!Number.isFinite(end)||end<=start)return [];
 const t=new Date(start),out:number[]=[];
 if(weekly){t.setHours(0,0,0,0);t.setDate(t.getDate()+1);}
 else{t.setMinutes(0,0,0);t.setHours(t.getHours()+1);}
 for(let i=0;i<200&&t.getTime()<end;i++){
  if(t.getTime()>start)out.push(t.getTime());
  if(weekly)t.setDate(t.getDate()+1);else t.setHours(t.getHours()+1);
 }
 return out;
}
export function historyFallbackTicks(start:number,end:number):number[]{
 const out:number[]=[],d=new Date(start);d.setHours(0,0,0,0);
 for(let i=0;i<3&&d.getTime()<end;i++){
  for(const h of [6,12,18]){const at=new Date(d);at.setHours(h,0,0,0);if(at.getTime()>start&&at.getTime()<end)out.push(at.getTime());}
  d.setDate(d.getDate()+1);
 }
 return out;
}

/** The user's measured ratio, not a documented OpenAI entitlement. */
export const EMPIRICAL_FIVE_HOUR_WEEKLY_COST=15.6;
export function weeklyBudgetGuides():number[]{
 return Array.from({length:Math.floor(100/EMPIRICAL_FIVE_HOUR_WEEKLY_COST)},(_,i)=>
  Number(((i+1)*EMPIRICAL_FIVE_HOUR_WEEKLY_COST).toFixed(1)));
}
/** Compare the latest measured remaining quota with the schedule's linear
 * remaining target at that same observation time, never extrapolating idle 5h. */
export function quotaDeviation(used:number|null|undefined,checkedAt:string|null|undefined,reset:string|null|undefined,span:number,valid:boolean):number|null{
 const remaining=quotaRemaining(used),at=Date.parse(checkedAt??""),end=Date.parse(reset??"");
 if(!valid||remaining===null||!Number.isFinite(at)||!Number.isFinite(end)||span<=0||at<end-span||at>end)return null;
 return remaining-100*(end-at)/span;
}
export function deviationLabel(delta:number|null):string{
 if(delta===null)return "";
 const rounded=Math.round(Math.abs(delta)*10)/10;
 return rounded===0?"理想 0%":`理想 ${delta>0?"+":"−"}${rounded.toFixed(1)}%`;
}
export type TimelineEvent={at:string;kind:string;detail:string};
export type ResetMarker={at:number;label:string;kind:"used"|"possible"|"expiry"|"global"};
/** Show confirmed use/expiry, not reminders or arming. Never infer usage from
 * an expired timestamp or a failed/cancelled attempt. The current credit list
 * only supplies future expiries, so a consumed credit's old expiry disappears. */
export function resetHistoryEvents(events:readonly TimelineEvent[],globalLast:string|null|undefined,now:number):TimelineEvent[]{
 const last=Date.parse(globalLast??"");
 const canonical=events.filter(e=>e.kind==="global_reset"&&e.detail.includes("公開紀錄時間")&&Date.parse(e.at)<=now);
 if(Number.isFinite(last)&&last<=now&&!canonical.some(e=>Date.parse(e.at)===last))
  canonical.push({at:new Date(last).toISOString(),kind:"global_reset",detail:"Global Reset（公開紀錄時間 · codex-reset.com）"});
 const canonicalTimes=canonical.map(e=>Date.parse(e.at));
 const rows=events.filter(e=>e.kind!=="global_reset"||(!e.detail.includes("公開紀錄時間")&&!canonicalTimes.some(t=>Math.abs(Date.parse(e.at)-t)<=3*HOUR)));
 const seen=new Set<number>();
 for(const e of canonical){
  const t=Date.parse(e.at);
  if(!seen.has(t)){rows.push(e);seen.add(t);}
 }
 return rows;
}
export function resetMarkers(events:readonly TimelineEvent[],credits:readonly CreditExpiry[],globalLast:string|null|undefined,start:number,end:number,now:number):ResetMarker[]{
 const marks:ResetMarker[]=[];
 const canonicalUses=events.filter(e=>e.kind==="banked_reset"&&e.detail.includes("已使用（OpenAI 確認")).map(e=>Date.parse(e.at));
 const add=(at:number,label:string,kind:ResetMarker["kind"])=>{
  if(Number.isFinite(at)&&at>=start&&at<=end&&!marks.some(m=>m.kind===kind&&m.at===at))marks.push({at,label,kind});
 };
 for(const e of resetHistoryEvents(events,globalLast,now)){
  const at=Date.parse(e.at);
  if(at>now)continue;
  if(e.kind==="banked_expired")add(at,"券已到期","expiry");
  if(e.kind==="banked_reset"){
   if(/推測|疑似|未確認/.test(e.detail)&&/使用|重置/.test(e.detail))add(at,"疑似用券","possible");
   else if(!/取消|待命|未使用|失敗|不可用|未套用|尚未/.test(e.detail)&&/使用|重置/.test(e.detail)){
    if(e.detail.includes("已使用（OpenAI 確認")||!canonicalUses.some(t=>Math.abs(t-at)<=120000))add(at,"已用券","used");
   }
  }
  if(e.kind==="global_reset")add(at,e.detail.includes("公開紀錄時間")?"Global Reset":"Global Reset (觀測)","global");
 }
 for(const credit of activeCreditsByExpiry(credits,now))add(Date.parse(credit.expires_at),"券到期","expiry");
 return marks.sort((a,b)=>a.at-b.at);
}


/** A week is a seven-day interval; weekdays are more useful than dates here. */
export function weekdayTick(at:number,edge=false):string{
 const day=new Date(at);
 const name="日一二三四五六"[day.getDay()];
 return edge?name+"\n"+String(day.getHours()).padStart(2,"0")+":"+String(day.getMinutes()).padStart(2,"0"):name;
}
/** Show only the confirmed current 5h interval inside the weekly view.
 * It occupies 5/168 of the week, so a full sawtooth overlay is unreadable. */
export function currentFiveHourBand(reset:string|null|undefined,confirmed:boolean,start:number,end:number,now:number):[number,number]|null{
 const until=Date.parse(reset??""),from=until-5*HOUR;
 if(!confirmed||!Number.isFinite(until)||until<=now||from>now||until<start||from>end)return null;
 return [Math.max(start,from),Math.min(end,until)];
}
