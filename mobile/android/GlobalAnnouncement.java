package com.christorng.androidcodextools;
import java.time.*;
import java.util.Locale;
import java.util.regex.*;

// Same bounded, explicit Pacific deadline parser as the desktop Rust client.
// No probabilistic, undated, or vaguely worded hints become scheduled targets.
final class GlobalAnnouncement {
    private static final Pattern CLOCK=Pattern.compile("^([0-9]{1,2})(?::([0-9]{2}))?\\s*(am|pm)\\s+(pst|pdt)$");
    private GlobalAnnouncement(){}
    static String explicitPacificDeadline(String summary,String posted){
        try{
            String text=summary.toLowerCase(Locale.ROOT);
            if(!text.contains("reset"))return "";
            int split=text.indexOf("lands by ");
            if(split<0)return "";
            String before=text.substring(0,split);
            boolean tomorrow=before.contains("tomorrow"),today=before.contains("today");
            if(tomorrow==today)return "";
            String time=text.substring(split+"lands by ".length()).split("\\.",2)[0].trim();
            Matcher m=CLOCK.matcher(time);
            if(!m.matches())return "";
            int hour=Integer.parseInt(m.group(1)),minute=m.group(2)==null?0:Integer.parseInt(m.group(2));
            if(hour<1||hour>12||minute>=60)return "";
            ZoneOffset zone=ZoneOffset.ofHours("pst".equals(m.group(4))?-8:-7);
            LocalDate day=Instant.parse(posted).atOffset(zone).toLocalDate();
            if(tomorrow)day=day.plusDays(1);
            return day.atTime(hour%12+("pm".equals(m.group(3))?12:0),minute).atOffset(zone).toInstant().toString();
        }catch(RuntimeException invalid){return "";}
    }
    static long pollIntervalMs(long deadline,long now){
        return deadline>0&&now>=deadline-3600_000L&&now<=deadline+3*3600_000L?600_000L:3600_000L;
    }
}
