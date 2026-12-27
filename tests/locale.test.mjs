import test from "node:test";
import assert from "node:assert/strict";
import {languagePreference,resolveLocale,text,setLocale,weekday,chartLabels} from "../src/locale.ts";
test("system follows Chinese or English; manual overrides independent of system",()=>{
 assert.equal(languagePreference("junk"),"system");
 assert.equal(resolveLocale("system","zh-TW"),"zh-TW");
 assert.equal(resolveLocale("system","zh-CN"),"zh-TW");
 assert.equal(resolveLocale("system","en-US"),"en");
 assert.equal(resolveLocale("system","ja-JP"),"en");
 assert.equal(resolveLocale("en","zh-TW"),"en");
 assert.equal(resolveLocale("zh-TW","en-GB"),"zh-TW");
});
test("canonical event messages and chart labels translate without changing stored content",()=>{
 const raw="接續請求已完成，稍後只查詢用量以確認新 5h 視窗 (Android)";
 setLocale("en");
 assert.match(text(raw),/Continuation request completed/);
 assert.equal(text("82% 剩餘"),"82% left");
 assert.equal(text("5h 視窗已確認啟動 · 下次可開始：12/28 08:22"),"5h active · next start: 12/28 08:22");
 assert.equal(weekday(1),"Mon");
 const option={series:[{name:"週用量",data:[[1,2]]}]};
 assert.equal(chartLabels(option).series[0].name,"Weekly usage");
 assert.equal(option.series[0].name,"週用量");
 setLocale("zh-TW");
 assert.equal(text(raw),raw);
 assert.equal(weekday(1),"一");
});
