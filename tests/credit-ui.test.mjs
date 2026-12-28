import test from "node:test";
import assert from "node:assert/strict";
import {nearestCredit,activeCreditsByExpiry,compactLocalDateTime,chartTooltipPosition,quotaInteriorTicks,bankedCountdown,bankedWarningStage,bankedResetEligibility,bankedResetNeedsAttention,bankedQuotaLabel,timelineTicks,historyFallbackTicks,DAY,HOUR,weeklyBudgetGuides,quotaDeviation,deviationLabel,resetMarkers,resetHistoryEvents,weekdayTick,currentFiveHourBand} from "../src/credit-ui.ts";
const now=Date.parse("2026-10-30T12:00:00Z"),future=(ms)=>new Date(now+ms).toISOString();
test("nearest unexpired credit uses expiry, not API array order",()=>{
 assert.equal(nearestCredit([{id:"late",expires_at:future(12*DAY)},{id:"old",expires_at:future(-DAY)},{id:"soon",expires_at:future(2*DAY)}],now)?.id,"soon");
});
test("reminder boundaries at 7d 3d 2d 1d 5h",()=>{
 for(const [ms,stage] of [[7*DAY,"7d"],[3*DAY,"3d"],[2*DAY,"2d"],[DAY,"1d"],[5*HOUR,"5h"]])
  assert.equal(bankedWarningStage(future(ms),now),stage);
 assert.equal(bankedWarningStage(future(8*DAY),now),null);
 assert.equal(bankedWarningStage(future(-HOUR),now),null);
 assert.equal(bankedCountdown(future(DAY+2*HOUR+30*60000),now),"1天 2小時 30分");
});
test("5h whole-hour ticks and weekly local-midnight ticks",()=>{
 const at=new Date("2026-10-30T10:32:00").getTime();
 assert.ok(timelineTicks(at,at+5*HOUR,false).every(t=>new Date(t).getMinutes()===0));
 assert.ok(timelineTicks(at,at+7*DAY,true).every(t=>new Date(t).getHours()===0));
});
test("history 06/12/18 labels exist with no real 5h window",()=>{
 const at=new Date("2026-10-30T00:00:00").getTime();
 assert.deepEqual(historyFallbackTicks(at,at+DAY).map(t=>new Date(t).getHours()),[6,12,18]);
});

test("all valid banked credits sorted by expiry, including equal-expiry entries",()=>{
 const credits=[
  {id:"last",expires_at:future(8*DAY)},{id:"expired",expires_at:future(-DAY)},
  {id:"first-z",expires_at:future(DAY)},{id:"second",expires_at:future(3*DAY)},{id:"first-a",expires_at:future(DAY)}
 ];
 assert.deepEqual(activeCreditsByExpiry(credits,now).map(c=>c.id),["first-a","first-z","second","last"]);
 assert.equal(nearestCredit([...credits].reverse(),now)?.id,"first-a");
 assert.equal(credits[0].id,"last"); // API payload remains unchanged
});
test("compact expiration omits year, seconds and timezone suffix",()=>{
 const display=compactLocalDateTime("2026-11-06T22:22:29.313184Z");
 assert.match(display,/\d{1,2}\/\d{1,2}\s+\d{2}:\d{2}/);
 assert.doesNotMatch(display,/2026|Z|313184/);
});
test("tooltip stays inside chart and prefers pointer left",()=>{
 assert.deepEqual(chartTooltipPosition([250,85],[360,180],[120,60]),[112,55]);
 assert.deepEqual(chartTooltipPosition([20,8],[360,180],[120,60]),[38,6]);
 const [x,y]=chartTooltipPosition([5,175],[150,180],[125,80]);
 assert.ok(x>=0&&x+125<=150&&y>=0&&y+80<=180);
});
test("quota edge labels take priority over intermediate ticks",()=>{
 const from=0,to=5*HOUR,width=320;
 const visible=quotaInteriorTicks([HOUR,2*HOUR,3*HOUR,4*HOUR],from,to,width,false);
 assert.ok(visible.every(t=>{const x=5+(width-10)*t/to;return x>=72&&x<=width-72;}));
 assert.ok(visible.length<4);
});

test("manual banked redemption follows the official strict below-80% rule",()=>{
 const quota=(five,weekly,plan="plus")=>bankedResetEligibility({five_hour:five,weekly,plan});
 assert.equal(quota(0,2).eligible,false); // Screenshot: 5h 100%, week 98%
 assert.equal(quota(20,20).eligible,false); // Remaining exactly 80% does not qualify
 assert.equal(quota(20.1,0).eligible,true);
 assert.equal(quota(0,20.1).eligible,true);
 assert.equal(quota(100,0).eligible,true);
 assert.equal(quota(100,19,"pro").eligible,false); // Pro covers only weekly
 assert.equal(quota(100,20.1,"pro").eligible,true);
 assert.equal(quota(null,null).known,false);
 assert.equal(quota(Number.NaN,null).eligible,false);
 assert.equal(bankedQuotaLabel(98),"98%");
 assert.equal(bankedQuotaLabel(null),"尚無資料");
});

test("weekly budget grid counts estimated full windows from zero; deviation compares the actual sample time",()=>{
 assert.deepEqual(weeklyBudgetGuides(),[15.6,31.2,46.8,62.4,78,93.6]);
 const end=future(2.5*HOUR);
 assert.equal(quotaDeviation(30,future(0),end,5*HOUR,true),20);
 assert.equal(quotaDeviation(80,future(0),end,5*HOUR,true),-30);
 assert.equal(quotaDeviation(30,future(0),end,5*HOUR,false),null);
 assert.equal(quotaDeviation(20,future(-4*HOUR),end,5*HOUR,true),null);
 assert.equal(deviationLabel(20),"理想 +20.0%");
 assert.equal(deviationLabel(-30),"理想 −30.0%");
});
test("reset markers are consumption/expiration/history facts, not armed/reminder placeholders",()=>{
 const event=(diff,kind,detail)=>({at:future(diff),kind,detail});
 const events=[
  event(-2*HOUR,"global_reset","Global Reset（公開紀錄時間 · codex-reset.com）"),
  event(-1.8*HOUR,"global_reset","Global Reset（公開紀錄確認）"),
  event(-HOUR,"banked_reset","Banked Reset 用盡後自動使用一次 · 已待命"),
  event(-30*60000,"banked_reset","待命的 Banked Reset 已不可用，取消待命"),
  event(-20*60000,"banked_reset","Banked Reset 手動使用 · 重置 2 個視窗"),
  event(-15*60000,"banked_expired","Banked Reset 已到期"),
  event(2*HOUR,"banked_reminder","到期提醒")
 ];
 const used=resetMarkers(events,[],future(-2*HOUR),now-3*HOUR,now+3*HOUR,now);
 assert.deepEqual(used.map(m=>[m.kind,m.at]),[["global",now-2*HOUR],["used",now-20*60000],["expiry",now-15*60000]]);
 const withValid=resetMarkers(events,[{id:"active",expires_at:future(HOUR)},{id:"expired",expires_at:future(-HOUR)}],future(-2*HOUR),now-3*HOUR,now+3*HOUR,now);
 assert.equal(withValid.at(-1).at,now+HOUR);
 assert.equal(withValid.at(-1).label,"券到期");
 assert.equal(resetHistoryEvents(events,future(-2*HOUR),now).filter(e=>e.kind==="global_reset").length,1);
});

test("canonical bank use markers supersede nearby detailed legacy messages, not distinct uses",()=>{
 const at=now-HOUR,canonical=(t)=>({at:new Date(t).toISOString(),kind:"banked_reset",detail:"Banked Reset 已使用（OpenAI 確認 · desktop）"});
 const detail={at:new Date(at+1000).toISOString(),kind:"banked_reset",detail:"Banked Reset 已使用 · 重置 2 個視窗"};
 const marks=resetMarkers([canonical(at),detail,canonical(at+60000)],[],null,now-2*HOUR,now,now);
 assert.deepEqual(marks.filter(m=>m.kind==="used").map(m=>m.at),[at,at+60000]);
});

test("weekday labels and current confirmed 5h band rather than compressed repeated traces",()=>{
 const start=new Date(2026,11,26,13,30).getTime(),end=start+7*DAY,now=start+HOUR;
 assert.equal(weekdayTick(start),"六");
 assert.equal(weekdayTick(start,true),"六\n13:30");
 const reset=new Date(start+5*HOUR).toISOString();
 assert.deepEqual(currentFiveHourBand(reset,true,start,end,now),[start,start+5*HOUR]);
 assert.equal(currentFiveHourBand(reset,false,start,end,now),null);
 assert.equal(currentFiveHourBand(reset,true,start,end,start+6*HOUR),null);
});

test("banked attention only when a fresh affected quota is exhausted and a credit is available",()=>{
 const q=(five,weekly,plan="plus")=>({five_hour:five,weekly,plan});
 assert.equal(bankedResetNeedsAttention(q(100,50),1,true),true);
 assert.equal(bankedResetNeedsAttention(q(50,100),1,true),true);
 assert.equal(bankedResetNeedsAttention(q(99,99),1,true),false);
 assert.equal(bankedResetNeedsAttention(q(100,100),0,true),false);
 assert.equal(bankedResetNeedsAttention(q(100,100),1,false),false);
 assert.equal(bankedResetNeedsAttention(q(100,90,"pro"),1,true),false);
 assert.equal(bankedResetNeedsAttention(q(10,100,"pro"),1,true),true);
 assert.equal(bankedResetNeedsAttention(q(null,null),1,true),false);
});
