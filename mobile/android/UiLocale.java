package com.christorng.androidcodextools;

import android.content.Context;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class UiLocale {
    private static Pattern pattern;
    private static JSONObject catalog;
    private UiLocale(){}
    static boolean english(Context c){
        String setting=Scheduler.prefs(c).getString("ui_language","system");
        return "en".equals(setting)||("system".equals(setting)&&
            !"zh".equals(c.getResources().getConfiguration().getLocales().get(0).getLanguage()));
    }
    private static synchronized boolean load(Context c){
        if(pattern!=null)return true;
        try(InputStream input=c.getAssets().open("locale-en.json");ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] b=new byte[4096];int n;
            while((n=input.read(b))!=-1)out.write(b,0,n);
            catalog=new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
            List<String> keys=new ArrayList<>();
            for(Iterator<String> it=catalog.keys();it.hasNext();){String key=it.next();if(key.length()>1)keys.add(key);}
            keys.sort(Comparator.comparingInt(String::length).reversed());
            StringJoiner joined=new StringJoiner("|");for(String k:keys)joined.add(Pattern.quote(k));
            pattern=Pattern.compile(joined.toString());return true;
        }catch(Exception e){return false;}
    }
    static String text(Context c,String raw){
        if(raw==null)return raw;
        if(!english(c))return raw.replace("Global Reset","全域重置").replace("Banked Reset","預存重置").replace("Reset","重置").replace("5h","5 小時").replace("5H","5 小時").replace("1w","1 週").replace("reset=","重置時間=").replace("Job","工作");
        if(!load(c))return raw;
        Matcher m=pattern.matcher(raw);StringBuffer out=new StringBuffer();
        while(m.find()){
            String translated=catalog.optString(m.group(),m.group());
            if(m.start()>0&&Character.isLetterOrDigit(raw.charAt(m.start()-1))&&!translated.isEmpty()&&Character.isLetter(translated.charAt(0)))translated=" "+translated;
            if(m.end()<raw.length()&&Character.isLetterOrDigit(raw.charAt(m.end()))&&!translated.isEmpty()&&Character.isLetterOrDigit(translated.charAt(translated.length()-1)))translated+=" ";
            m.appendReplacement(out,Matcher.quoteReplacement(translated));
        }
        m.appendTail(out);
        return out.toString().replaceAll("(\\d+)\\s*天","$1d").replaceAll("(\\d+)\\s*小時","$1h").replaceAll("(\\d+)\\s*分鐘","$1 min").replace("（","(").replace("）",")").replace("：",": ").replace("，",", ").replace("。",". ").replace("；","; ");
    }
}
