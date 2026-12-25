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
 const leftEdge=72,rightEdge=width-72,minGap=weekly?42:38;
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
