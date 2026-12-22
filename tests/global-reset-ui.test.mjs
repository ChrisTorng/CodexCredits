import test from "node:test";
import assert from "node:assert/strict";
import {globalResetSummary} from "../src/global-reset-ui.ts";
const last="2026-10-28T06:35:00Z";
test("only observed last reset, elapsed days and historical median are shown",()=>{
 const now=Date.parse("2026-11-04T14:30:00Z");
 const text=globalResetSummary({last_reset_at:last,avg_days:2.1,median_days:2,
  median_estimate_at:"2026-10-30T08:41:00Z",p24:36,p48:59,age_days:2},now);
 assert.match(text,/上次/);assert.match(text,/已 7\.3 天/);assert.match(text,/中位數 2\.0 天/);
 assert.doesNotMatch(text,/10\/30|24h|48h|36%|59%|預估|推估|下一次|平均/);
});
test("a future/invalid last reset is never presented as history",()=>{
 assert.match(globalResetSummary({last_reset_at:"2026-12-25T00:00:00Z",avg_days:3,median_days:2},
  Date.parse("2026-12-23T12:00:00Z")),/時間異常/);
 assert.match(globalResetSummary(null),/尚無資料/);
});
