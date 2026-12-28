import test from "node:test";
import assert from "node:assert/strict";
import {globalResetSummary,calendarResets,calendarMonth,calendarRecentWeeks} from "../src/global-reset-ui.ts";
const last="2026-10-28T06:35:00Z";
test("only observed last reset and elapsed hours/minutes are shown",()=>{
 const now=Date.parse("2026-11-04T14:30:00Z");
 const text=globalResetSummary({last_reset_at:last,avg_days:2.1,median_days:2,
  median_estimate_at:"2026-10-30T08:41:00Z",p24:36,p48:59,age_days:2},now);
 assert.match(text,/上次/);assert.match(text,/已 175 小時 55 分/);assert.doesNotMatch(text,/中位數/);
 assert.doesNotMatch(text,/10\/30|24h|48h|36%|59%|預估|推估|下一次|平均/);
});
test("a future/invalid last reset is never presented as history",()=>{
 assert.match(globalResetSummary({last_reset_at:"2026-12-25T00:00:00Z",avg_days:3,median_days:2},
  Date.parse("2026-12-23T12:00:00Z")),/時間異常/);
 assert.match(globalResetSummary(null),/尚無資料/);
});
test("only a still-pending dated announcement appears, not a historic estimate",()=>{
 const now=Date.parse("2026-12-26T05:20:00Z");
 const g={last_reset_at:"2026-12-25T22:49:12Z",avg_days:3,median_days:2,
  announcement_post_at:"2026-12-25T22:49:48Z",announced_deadline_at:"2026-12-27T00:00:00Z"};
 assert.match(globalResetSummary(g,now),/公告最遲/);
 assert.match(globalResetSummary(g,Date.parse("2026-12-27T00:00:00Z")),/逾時.*待確認/);
 assert.doesNotMatch(globalResetSummary({...g,last_reset_at:"2026-12-26T04:00:00Z"},now),/公告最遲/);
});

test("calendar uses full verified public history, not local retention or unannounced future estimates",()=>{
 const now=new Date(2026,11,26,12).getTime();
 const past=new Date(2026,9,3,11).toISOString(),recent=new Date(2026,11,25,10).toISOString();
 const future=new Date(2026,11,27,8).toISOString();
 const g={last_reset_at:recent,avg_days:3,median_days:2,verified_reset_times:[past,recent,recent,"invalid",future],
  announcement_post_at:new Date(2026,11,25,12).toISOString(),announced_deadline_at:future};
 assert.deepEqual(calendarResets(g,now).map(r=>r.kind),["observed","observed","announced"]);
 const oct=calendarMonth(2026,9,g,now);
 assert.equal(oct.days[2].resets.length,1);
 assert.equal(calendarMonth(2026,11,g,now).days[26].resets[0].kind,"announced");
 assert.equal(calendarResets({...g,announcement_post_at:null,verified_reset_times:[past,recent]},now).length,2);
 assert.equal(calendarResets({...g,verified_reset_times:[past,recent]},Date.parse(future)).filter(x=>x.kind==="announced").length,0);
 assert.equal(calendarResets({...g,verified_reset_times:[past,recent]},Date.parse(future)).filter(x=>x.kind==="overdue").length,1);
});

test("five weeks ending at the announced week or today, crossing months",()=>{
 const now=new Date(2026,11,26,12).getTime();
 const target=new Date(2026,11,28,8).toISOString();
 const g={last_reset_at:new Date(2026,11,25,10).toISOString(),avg_days:null,median_days:null,
  announcement_post_at:new Date(2026,11,26,1).toISOString(),announced_deadline_at:target};
 const days=calendarRecentWeeks(g,now);
 assert.equal(days.length,35);
 assert.equal(new Date(days[0].at).getDay(),0);
 assert.equal(new Date(days[28].at).getDate(),27);
 assert.equal(days[29].resets[0].kind,"announced");
 assert.equal(new Date(calendarRecentWeeks(null,now)[34].at).getDate(),26);
});

test("Global Reset target only replaces a later weekly deadline and starts at current remaining",async()=>{
 const {globalQuotaPlan,globalResetCard}=await import("../src/global-reset-ui.ts");
 const h=3600000,now=Date.parse("2026-12-27T23:00:00Z"),iso=t=>new Date(t).toISOString();
 const g={last_reset_at:iso(now-24*h),avg_days:null,median_days:null,announcement_post_at:iso(now-h),announced_deadline_at:iso(now+5*h)};
 const end=iso(now+24*h),p=globalQuotaPlan(g,end,20,now);
 assert.deepEqual(p.ideal[0],[now,80]);
 assert.equal(p.end,now+5*h);
 assert.ok(Math.abs(p.target-64.4)<1e-8);
 assert.equal(globalQuotaPlan(g,iso(now+4*h),20,now),null);
 assert.equal(globalQuotaPlan(g,iso(now+5*h),20,now),null);
 assert.equal(globalQuotaPlan(g,end,20,now+5*h),null);
 assert.equal(globalResetCard(g,now+5*h+60000).overdue,true);assert.match(globalResetCard(g,now+5*h+60000).countdown,/逾時.*待確認/);
 assert.equal(globalResetCard({...g,last_reset_at:iso(now+5*h+60000)},now+5*h+60000).countdown,"");
 const newAnnouncement={...g,announcement_post_at:iso(now+5*h+60000),announced_deadline_at:iso(now+8*h)};
 assert.ok(globalQuotaPlan(newAnnouncement,end,20,now+6*h));
 assert.equal(globalQuotaPlan(g,end,null,now),null);
 assert.equal(globalQuotaPlan({...g,last_reset_at:iso(now-h/2)},end,20,now),null);
 const reachable=globalQuotaPlan(g,end,90,now);
 assert.ok(reachable.target<1e-8);
 const card=globalResetCard(g,now);
 assert.match(card.announcement,/公告/);assert.equal(card.countdown,"剩 5h");
});

test("Global Reset projection respects a depleted or partly spent active 5h window",async()=>{
 const {globalQuotaPlan}=await import("../src/global-reset-ui.ts");
 const h=3600000,now=Date.parse("2026-12-27T23:00:00Z"),iso=t=>new Date(t).toISOString();
 const g={last_reset_at:iso(now-24*h),avg_days:null,median_days:null,announcement_post_at:iso(now-h),announced_deadline_at:iso(now+5*h)};
 const end=iso(now+24*h);
 const p=globalQuotaPlan(g,end,20,now,{used:100,reset:iso(now+2*h),confirmed:true});
 assert.deepEqual(p.ideal.slice(0,2),[[now,80],[now+2*h,80]]);
 assert.ok(Math.abs(p.target-(80-15.6*3/5))<1e-8);
 const partial=globalQuotaPlan(g,end,20,now,{used:90,reset:iso(now+4*h),confirmed:true});
 assert.ok(Math.abs(partial.target-(80-1.56-15.6/5))<1e-8);
 assert.ok(partial.ideal.length>=4);
 const reachable=globalQuotaPlan(g,end,97,now,{used:100,reset:iso(now+2*h),confirmed:true});
 assert.ok(reachable.target<1e-8);
});
