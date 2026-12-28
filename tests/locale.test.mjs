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
 assert.match(text(raw),/5 小時/);
 assert.equal(text("Global Reset"),"全域重置");
 assert.equal(text("Banked Reset"),"預存重置");
 assert.equal(text("開始 5h"),"開始 5 小時");
 assert.equal(text("codex-reset.com"),"codex-reset.com");
 assert.equal(weekday(1),"一");
});
test("chart localization never changes structural strings or hex colors in either locale",()=>{
 const option={backgroundColor:"#1f2227",grid:{borderColor:"#3d424b"},xAxis:{type:"time"},legend:{data:["5 小時","週用量"]},series:[{name:"週用量",type:"line",data:[[1,2]],lineStyle:{color:"#e89134"},markLine:{data:[{xAxis:5,lineStyle:{color:"#3d424b"},label:{formatter:"G 公告"}}]}}],graphic:[{style:{text:"G 期限",fill:"#a6acb7"}}]};
 for(const lang of ["zh-TW","en"]){
  setLocale(lang);
  const out=chartLabels(option);
  assert.equal(out.grid.borderColor,"#3d424b");
  assert.equal(out.series[0].markLine.data[0].lineStyle.color,"#3d424b");
  assert.equal(out.backgroundColor,"#1f2227");
  assert.equal(out.graphic[0].style.fill,"#a6acb7");
  assert.equal(out.series[0].lineStyle.color,"#e89134");
  assert.equal(out.xAxis.type,"time");
  assert.deepEqual(out.series[0].data,[[1,2]]);
  assert.notEqual(out.series[0].markLine.data[0].label.formatter,"G 公告");
  assert.equal(out.legend.data[1],lang==="en"?"Weekly usage":"週用量");
 }
 setLocale("zh-TW");
});
