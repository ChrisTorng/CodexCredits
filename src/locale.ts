// Localization is applied at display boundaries only. Stored history, schedule
// identifiers, credentials and source event text stay unchanged.
import messages from "./locale-en.json" with {type:"json"};
export type Language="system"|"zh-TW"|"en";
export type Locale="zh-TW"|"en";
export function languagePreference(value:unknown):Language {
 return value==="zh-TW"||value==="en"?value:"system";
}
export function resolveLocale(value:unknown,system:string):Locale {
 const preference=languagePreference(value);
 return preference==="system"?(/^zh(?:-|$)/i.test(system)?"zh-TW":"en"):preference;
}
let current:Locale="zh-TW";
export function locale(){return current;}
const catalog:Record<string,string>=messages;
const han=/[\u3400-\u9fff]/;
const terms=/Global Reset|Banked Reset|\bReset\b|\d+h\b|\d+m\b|\d+d\b|\b1w\b|\breset=|G (?:期限|公告|重置)|\bJob\b/i;
const needsLocale=(s:string)=>han.test(s)||terms.test(s);
function traditionalTerms(s:string):string{
 return s.replace(/Global Reset/gi,"全域重置").replace(/Banked Reset/gi,"預存重置")
  .replace(/\bReset\b/g,"重置").replace(/\breset=/g,"重置時間=")
  .replace(/(\d+)h(?![a-z])/gi,"$1 小時").replace(/(\d+)m(?![a-z])/g,"$1 分").replace(/(\d+)d(?![a-z])/g,"$1 天")
  .replace(/\b1w\b/g,"1 週").replace(/G 公告/g,"全域公告").replace(/G 重置/g,"全域重置").replace(/G 期限/g,"全域期限")
  .replace(/\bJob\b/g,"工作");
}
const escape=(s:string)=>s.replace(/[.*+?^${}()|[\]\\]/g,"\\$&");
// Longest exact phrases first; only numeric suffixes/standalone weekdays
// translate single characters, to avoid changing unrelated Chinese log text.
const keys=Object.keys(catalog).filter(k=>k.length>1).sort((a,b)=>b.length-a.length);
const combined=new RegExp(keys.map(escape).join("|"),"g");
const weekdays:Record<string,string>={日:"Sun",一:"Mon",二:"Tue",三:"Wed",四:"Thu",五:"Fri",六:"Sat"};
export function text(value:unknown):string {
 const s=String(value??"");
 if(current==="zh-TW")return traditionalTerms(s);
 if(!han.test(s))return s;
 if(Object.hasOwn(catalog,s.trim())){
  const match=s.trim(),translated=catalog[match];
  return s.slice(0,s.indexOf(match))+translated+s.slice(s.indexOf(match)+match.length);
 }
 if(/^[日一二三四五六](?:\s+[日一二三四五六])*([\n ]*\d{2}:\d{2}.*)?$/.test(s))
  return s.replace(/[日一二三四五六]/g,x=>weekdays[x]);
 if(/^[日一二三四五六](?:\n\d{2}:\d{2})?$/.test(s))return s.replace(/[日一二三四五六]/g,x=>weekdays[x]);
 let out=s.replace(combined,(match,offset:number)=>{
  const translated=catalog[match];
  const left=s[offset-1]??"",right=s[offset+match.length]??"";
  const prefix=/[\p{L}\p{N}%]/u.test(left)&&/^[A-Za-z]/.test(translated)?" ":"";
  const suffix=/[A-Za-z0-9):]$/.test(translated)&&/[\p{L}\p{N}]/u.test(right)?" ":"";
  return prefix+translated+suffix;
 });
 out=out.replace(/(\d+)\s*天/g,"$1d").replace(/(\d+)\s*小時/g,"$1h").replace(/(\d+)\s*分鐘/g,"$1 min").replace(/(\d+)\s*分(?![a-z])/g,"$1m").replace(/(\d+)\s*次/g,"$1×")
  .replace(/(?:^|(?<=[\s·]))剩\s*(?=\d)/g,"Left ").replace(/(?:^|(?<=[\s·]))已\s*(?=\d)/g,"Elapsed ")
  .replace(/(?:^|(?<=[\s·]))週(?=[\s\d—])/g,"Week")
  .replace(/（/g,"(").replace(/）/g,")").replace(/：/g,": ").replace(/，/g,", ").replace(/。/g,". ").replace(/；/g,"; ").replace(/？/g,"?").replace(/、/g,", ")
  .replace(/ {2,}/g," ").replace(/ +([,.);:!?])/g,"$1");
 return out;
}
// Static and dynamic text share this small DOM adapter. Retain the source text
// on each node/attribute, allowing in-place switches without reloading,
// changing form values, or translating the underlying application model.
const rawText=new WeakMap<Text,string>();
const rawAttrs=new WeakMap<Element,Map<string,string>>();
const attrs=["title","aria-label","placeholder"] as const;
function visit(el:Node){
 if(el.nodeType===Node.TEXT_NODE){
  const node=el as Text,raw=rawText.get(node)??node.data;
  if(needsLocale(raw)){rawText.set(node,raw);const value=text(raw);if(node.data!==value)node.data=value;}
  return;
 }
 if(el instanceof Element){
  let map=rawAttrs.get(el);
  for(const attr of attrs){
   const raw=map?.get(attr)??el.getAttribute(attr);
   if(raw!==null&&raw!==undefined&&needsLocale(raw)){
    if(!map){map=new Map();rawAttrs.set(el,map);}map.set(attr,raw);el.setAttribute(attr,text(raw));
   }
  }
 }
 for(const child of Array.from(el.childNodes))visit(child);
}
export function localizeMarkup(el:Element){visit(el);}
export function setText(el:Element,value:unknown){
 const raw=String(value??""),node=document.createTextNode(text(raw));
 if(needsLocale(raw))rawText.set(node,raw);el.replaceChildren(node);
}
export function setAttribute(el:Element,attr:string,value:unknown){
 const raw=String(value??"");let map=rawAttrs.get(el);
 if(!map){map=new Map();rawAttrs.set(el,map);}map.set(attr,raw);el.setAttribute(attr,text(raw));
}
export function textNode(value:string){const node=document.createTextNode(text(value));if(needsLocale(value))rawText.set(node,value);return node;}
export function setLocale(value:Locale,root?:Element){
 current=value;
 if(root){document.documentElement.lang=current;document.documentElement.dataset.locale=current;visit(root);}
}
// ECharts options contain labels, legends, and marker captions, not persisted
// event data. Preserve structural keys and callbacks; translate string values
// solely in options presented to the chart.
export function chartLabels<T>(value:T,field=""):T{
 // Only human-readable strings may be translated. A CSS color such as
 // #3d424b contains a duration-like substring; translating it breaks both
 // canvas grid strokes and the legend's style. Structural values stay raw.
 if(typeof value==="string")return (["name","text","formatter","legend.data"].includes(field)?text(value):value) as T;
 if(Array.isArray(value))return value.map(v=>chartLabels(v,field)) as T;
 if(value&&typeof value==="object"&&Object.getPrototypeOf(value)===Object.prototype){
  return Object.fromEntries(Object.entries(value).map(([k,v])=>[k,chartLabels(v,field==="legend"&&k==="data"?"legend.data":k)])) as T;
 }
 return value;
}
export function weekday(index:number):string{return current==="en"?["Sun","Mon","Tue","Wed","Thu","Fri","Sat"][index]:"日一二三四五六"[index];}
